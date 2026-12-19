.text
.p2align 2
// va 0x11e620；x0=管道中的帧数 x19=position x20=this
cave:
  ldrb w9, [x20, #0x88]      // mIsInput
  cbnz w9, orig
  ldr  w10, [x20, #0x90]     // sampleRate
  mov  w11, #44100
  cmp  w10, w11
  b.ne orig
  cmp  x0, #0
  csel x0, x0, xzr, gt
  mov  w11, #DELAY
  add  x0, x0, x11
  ldr  x8, [x19]
  subs x8, x8, x0
  csel x8, x8, xzr, ge
  b    cave + (0xf22a4 - 0x11e620)
orig:
  cmp  x0, #1
  b    cave + (0xf2278 - 0x11e620)
hook:
  b    hook + (0x11e620 - 0xf2274)
