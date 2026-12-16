# 软件图形栈（andgfx / soft EGL / soft GLES2）

容器路线不依赖 host GPU，也不搬 AndVM 的 gfxstream blob。这一层自己实现：

| 文件 | 作用 |
| --- | --- |
| `andgfx.c/h` | 软件帧缓冲（RGBA8888 内部）、输出成 `ANDFB01\n` + RGB565 的 fb、触摸事件注入（单点 + 多点协议 B） |
| `egl_soft.c` | EGL 1.4 表面：`eglCreateWindowSurface` / `eglMakeCurrent` / `eglSwapBuffers`（Swap 即推 fb） |
| `gles2_soft.c` | GLES2 子集：shader 对象、纹理、FBO、viewport/scissor、alpha 混合、三角形/条带/扇形、`glReadPixels` |
| `test_quad.c` | 自检：4×4 棋盘纹理铺满 + 半透明色块叠加，推 fb |

## 设计要点

- **状态只有一份**：`libGLESv2.so` 持有全部状态；`libEGL.so` 通过 `ortui_surface_new/bind/present` 转发，避免两个 so 各存一份导致「EGL 绑了表面、GLES 还在画空表面」。
- **方向**：内部像素低字节是 R，输出 RGB565 时按 `R7 G6 B5` 重排（早期版本按 BGR 重排，画面颜色全错）。
- **viewport 为 0** 视作整屏——不少合成器第一帧就这么传。
- **uniform 解析** 跳过 `lowp/mediump/highp`；`sampler2D` 单独归类，否则颜色因子会被误认成采样器，整屏发黑。
- **纹理坐标** 支持 `GL_UNSIGNED_SHORT` + 4 分量（SurfaceFlinger 常见的「两个字节坐标」写法）。

## 验证情况

宿主（x86_64, gcc）实测：

```
gcc -O2 -fPIC -shared -o libGLESv2.so gles2_soft.c andgfx.c -lm
gcc -O2 -fPIC -shared -o libEGL.so egl_soft.c -L. -lGLESv2 -Wl,-rpath,. -lm
gcc -O2 -o test_quad test_quad.c -L. -lEGL -lGLESv2 -Wl,-rpath,. -lm
ORTUI_FB=quad.fb ORTUI_FB_SIZE=320x200 ./test_quad
```

输出 320×200 棋盘 + 半透明叠加层，采样像素 `(41,133,222)` 与纹理色 `#2E86DE` 一致，
方向、通道、混合都对。arm64 版本交叉编译为 `libEGL.so` / `libGLESv2.so` / `gltest`，
由 `DemoSystem.installGfx` 落到客机 `system/lib64` 与 `system/bin`，
界面上的「图形自检（软件 GL）」按钮就是跑 `gltest` 并解码 `ANDFB01` 显示。

## 未覆盖（诚实口径）

- 深度/模板、mipmap、MRT、复杂 GLSL（分支、循环、自定义函数）没有实现；
- 真实 GSI 的 SurfaceFlinger 合成尚未端到端跑通（缺的是 gralloc/binder 那一环，不是光栅）；
- 这不是 gfxstream 的替代品名分——gfxstream 的 GLES/Vulkan 命令流传输没做，做的是「不用它也能出画面」。
## 2026-12 补充

- `gfxstream_host.c` + `gfxstream_proto.h`：gfxstream 的 ASG 命令流子集在本进程内重放（`SET_WINDOW_SIZE / CREATE_CONTEXT / CREATE_SURFACE / UPLOAD_TEXTURE / SET_SHADERS / DRAW_QUAD / SWAP`），后端直接是自研软件 GL。`test_gfxstream.c` 编出一段含纹理、分支、循环的片元着色器命令流，回放后导出 PPM。
- 修 `glsl_vm.c` 的词法：`+= -= *= /=` 之前**没有合并成一个 token**，`a += 0.1` 被拆成 `a + = 0.1`，LHS 永不写回，导致所有累加类着色器结果恒为 0（`for` 循环形同空转）。修好后 `for-unroll` = 0.8、`for-floati` = 0.6、嵌套 `for + if` = 0.5，与手算一致；`test_glsl.c` 是这组回归用例。

## vc125 补充：gfxstream 跨进程（guest 录制 → host 重放）

- `gfxstreamd.c`：宿主端 daemon，`--sock <路径> --fb <ppm> [--once]` 监听 Unix 域套接字；
  协议 `u32 len` + ASG 流 → 应答 `i32 rc + u32 frames + u32 draws`。解码后走自研软 GL 出帧并导 PPM。
- `gfxstream_host.c`：表面尺寸变化时重建软表面（daemon 可被不同尺寸连接复用），并导出 `gfxstream_last_frames/draws`。
- `test_gfxstream.c`：新增 `--sock <路径>` 模式，把同一段带纹理/分支/循环着色器的命令流发给宿主。
- 宿主实测：daemon 启动后 `test_gfxstream --sock /tmp/gsd.sock` 返回 `rc=0 frames=1 draws=1`，`/tmp/gsd.ppm` 230KB。
- Kotlin：`gfxStackSelfTest()` 在原来的进程内回放后追加跨进程项（`gfxstream_sock=PASS/FAIL`）。

## libgfxenc.so（客机侧 EGL/GLES2 录制库，vc126）

对标 AndVM 的 `guest_egl` / `gles2_enc`：客机进程链接本库后照常调用 `egl*`/`gl*`，
库不直接光栅化，而是把调用录成 ASG 命令流，在 `eglSwapBuffers` 时连
`GFXSTREAM_SOCK` 发给宿主 `gfxstreamd` 重放（`GFXSTREAM_DUMP=<file>` 可另存原始流）。

- 头文件 `gfxenc.h`：原生窗口传 `struct gfe_window { int width, height; }`。
- 录制映射：`glClearColor/glClear` → `OP_CLEAR`（新增，负载 u32 `0xAARRGGBB`）；
  `glTexImage2D`（RGBA/RGB + UNSIGNED_BYTE）→ `OP_UPLOAD_TEXTURE`；
  `glCreateShader/glShaderSource/glCreateProgram/glAttachShader/glLinkProgram` → `OP_SET_SHADERS`；
  `glColor4f` 设色 + `glDrawArrays(count>=3)` → `OP_DRAW_QUAD`（全窗口、带绑定纹理）；
  `eglSwapBuffers` → `OP_SWAP` + `OP_FINISH` 并发送，打印 `[gfe] swap N 字节 -> 宿主 rc/frames/draws`。
- 编译：
  `gcc -O2 -w -shared -fPIC -o libgfxenc.so gfxenc.c -I.`
  `gcc -O2 -w -o test_gfxenc test_gfxenc.c -L. -lgfxenc -Wl,-rpath,'$ORIGIN'`
  交叉：`$CC -O2 -w -shared -fPIC -o assets/andbox/libgfxenc.so native/gfx/gfxenc.c`，
  静态自检 `assets/andbox/gfxenc_selftest-arm64`（`test_gfxenc.c gfxenc.c`）。
- 自检：`gfxstreamd --sock /tmp/gfe.sock --fb /tmp/gfe.ppm --once &`，
  `GFXSTREAM_SOCK=/tmp/gfe.sock test_gfxenc` → 宿主日志 `clear/upload texture/set shaders/draw quad/swap`。
