# DD远程 · 个人 fork 说明

基于上游 `ybblab/DD-Remote` **0.2.2**，只改被控端（Android Host）。控制端继续用官方原版即可，无需重新编译。

## 一句话

配对一次之后，同一局域网里连进来不再要访问密码；没有系统锁屏也能配对；不再强制设置访问密码。

## 改了什么

| 文件 | 改动 |
|---|---|
| `Fork.kt`（新增） | 两个开关：`NO_OWNER_CHECK`（跳过机主验证）、`NO_PASSWORD`（不要求访问密码）。改成 `false` 即恢复官方行为 |
| `AccessLock.kt` | 新增 `open` 状态与 `setOpen()`；`allows/isActive/touch` 增加 `lan` 参数，`免密 && 局域网` 直接放行；`isSet` 改为「有密码 **或** 开了免密」，否则没密码时远程服务根本不会启动 |
| `RemoteHttpServer.kt` | `/api/lock` 在局域网且免密时返回 `required:false`（官方控制端看到这个就直接进桌面）；9 处鉴权调用补上局域网标记；`X-DD-Unlock` 缺失时不再抛异常 |
| `Sessions.kt` | 生成配对邀请时不再要求系统锁屏（`NO_OWNER_CHECK`） |
| `ui/PasswordScreen.kt` | 机主验证改为直接通过；设置流程里加「不用密码，直接继续」 |
| `ui/HomeScreen.kt` | 「添加设备」页的机主验证同样跳过 |
| `ui/SettingsScreen.kt` | 「设置 → 控制」新增 **局域网免密** 开关（带二次确认）；版本号显示追加 `fork5` 以区分官方包 |
| `ui/AccessScreen.kt` | Root 失败时显示 root shell 自己输出的原因 |
| `access/RootShell.kt` | 四条执行路径：原生库 → `/data/local/tmp` 副本 → `su 2000 -c` → **以 root 身份直接跑引擎**；全部失败后执行诊断并回显 |
| `engine/EngineMain.java` `engine/ShellContext.java` `EngineBridge.kt` | 引擎原本硬校验 uid 2000，现同时接受 uid 0，让 root 能直接承载引擎（平台调用仍以 shell 身份归属） |
| `.github/workflows/android-host.yml` | CI：NDK 28.2 + CMake 3.22 + Go，先编 tsnet 再出 `assembleDebug`，上传 artifact |
| `MainActivity.kt` | 首次启动即开启免密；设置流程跳过密码页 |

## 行为边界

- 已配对设备 + 同一 Wi-Fi = 免密直进虚拟桌面
- 跨网（Tailscale / Tailcat）、未配对设备仍然要访问密码
- 免密开关默认开启（`NO_PASSWORD`），可在设置里关掉，关掉后就必须设密码才能远程
- debug 包用 CI 临时证书签名，**每次都要先卸载旧版再装**

## 自己出包

推 `main` 即触发 Actions，产物在 Actions run 页面的 artifacts 里（`dd-remote-host-debug`，内含 `app-debug.apk`）。
