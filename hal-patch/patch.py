"""给 StreamRemoteSubmix::refinePosition 打补丁：python3 patch.py <原库> <输出> <毫秒>"""
import pathlib, struct, subprocess, sys, tempfile

HERE = pathlib.Path(__file__).resolve().parent
HOOK, CAVE, CAVE_SIZE = 0xF2274, 0x11E620, 64  # 与 cave.s 中的地址一致

source, output, ms = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), int(sys.argv[3])
frames = ms * 441 // 10  # 44.1 kHz
if not 0 < frames < 65536:
    sys.exit("延迟超出范围")


def assemble(text: str) -> bytes:
    """用 clang 汇编，并从 Mach-O 目标文件中取出 __text。"""
    with tempfile.TemporaryDirectory() as tmp:
        asm, obj = pathlib.Path(tmp, "cave.s"), pathlib.Path(tmp, "cave.o")
        asm.write_text(text)
        subprocess.check_call(["clang", "-target", "arm64-apple-macos11", "-c", str(asm), "-o", str(obj)])
        data = obj.read_bytes()
    command = 32
    for _ in range(struct.unpack_from("<I", data, 16)[0]):
        kind, size = struct.unpack_from("<II", data, command)
        if kind == 0x19:  # LC_SEGMENT_64
            for i in range(struct.unpack_from("<I", data, command + 64)[0]):
                section = command + 72 + 80 * i
                if data[section:section + 16].rstrip(b"\0") == b"__text":
                    length, offset = struct.unpack_from("<QI", data, section + 40)
                    assert struct.unpack_from("<I", data, section + 60)[0] == 0, "存在未解析的重定位"
                    return data[offset:offset + length]
        command += size
    raise ValueError("没有找到 __text")


code = assemble((HERE / "cave.s").read_text().replace("DELAY", str(frames)))
assert len(code) == CAVE_SIZE + 4
lib = bytearray(source.read_bytes())
if struct.unpack_from("<I", lib, HOOK)[0] != 0xF100041F or any(lib[CAVE:CAVE + CAVE_SIZE]):
    sys.exit("原库与补丁不匹配")
lib[CAVE:CAVE + CAVE_SIZE] = code[:CAVE_SIZE]
lib[HOOK:HOOK + 4] = code[CAVE_SIZE:]
# 把空白处纳入代码段长度，便于工具和加载器识别。
headers = struct.unpack_from("<Q", lib, 32)[0]
for i in range(struct.unpack_from("<H", lib, 56)[0]):
    kind, flags = struct.unpack_from("<II", lib, headers + 56 * i)
    if kind == 1 and flags & 1:  # PT_LOAD + PF_X
        struct.pack_into("<QQ", lib, headers + 56 * i + 32, 0xC2660, 0xC2660)
output.write_bytes(lib)
