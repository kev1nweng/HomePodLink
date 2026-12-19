"""由 cave.s 生成补丁表：python3 patch.py <输出文件> <毫秒>

每行是“文件偏移 原字节 新字节”，由 module/customize.sh 在手机上写入。表中不含厂商文件。
"""
import pathlib, struct, subprocess, sys, tempfile

HERE = pathlib.Path(__file__).resolve().parent
HOOK, CAVE, CAVE_SIZE = 0xF2274, 0x11E620, 64  # 与 cave.s 中的地址一致
HOOK_STOCK = struct.pack("<I", 0xF100041F)  # cmp x0, #1
SEGMENT = 0xd0  # 代码段程序头中 p_filesz 和 p_memsz 的位置
SEGMENT_STOCK, SEGMENT_NEW = 0xc2610, 0xC2660  # 把空白处纳入代码段，便于工具和加载器识别

output, ms = pathlib.Path(sys.argv[1]), int(sys.argv[2])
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
sizes = lambda value: struct.pack("<QQ", value, value)
edits = [
    (SEGMENT, sizes(SEGMENT_STOCK), sizes(SEGMENT_NEW)),
    (HOOK, HOOK_STOCK, code[CAVE_SIZE:]),
    (CAVE, bytes(CAVE_SIZE), code[:CAVE_SIZE]),
]
output.write_text("".join(f"{at} {old.hex()} {new.hex()}\n" for at, old, new in edits))
