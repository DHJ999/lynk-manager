# 更新日志

## 1.1.5 — 2026-12-29

### 改进

- 应用名改为「**车机管家**」，并统一走 `R.string.app_name`：
  主界面标题、协议正文、卸载页标题、授权提示、反馈邮件主题、商城登记兜底名
  全部由 `strings.xml` 读取，不再各处写死
- 换用新 Logo：黑底青绿渐变圆角方块 +「Manager / LYNK++」字样，1024×1024 原图
  （`assets/icon-master.png`）重新生成全套图标：
  - `mipmap-mdpi` 256×256（车机 160dpi 取这一桶，桌面画 160px，留足余量）
  - `mipmap-hdpi` 72、`xhdpi` 96、`xxhdpi` 144、`xxxhdpi` 192（App 内 `IconLoader` 取 xxxhdpi）
  - 仓库根目录 `app-icon.png` 同步换新（512×512，README 顶部用）
  - 新增 `tools/make_icons.py` 可从原图一次性重新生成各密度图标
- 通知栏小图标换成自绘矢量 `drawable/ic_stat_lynk.xml`
  （圆角方块 + 镂空 M），替换原来的系统下载图标
- 清理 `LynkApp` 的改名回写逻辑：应用商城 `AppstoreProvider` 不支持 `update`
  （返回 0 行），现在已有记录只记 `exists`，桌面按包名直接读 APK 的 `android:label`
- 同步更新 `README.md` 顶部标题与图片 alt，以及 `scripts/grant-perms.*` 提示文案为「车机管家」

### 说明

- 改名 / 换图标后桌面 `IconCacheUtils` 仍可能缓存旧值，覆盖安装后需重启一次桌面
  （`adb shell am force-stop com.android.launcher3` 再回桌面）或重启车机生效

## 1.1.4 — 2026-12-27

### 新增

- 桌面「我的应用 → 第三方应用」显示 Lynk 管家：启动时向 OneOS 应用商城
  `content://com.geely.appstore.AppstoreProvider/appInfo` 登记自身
  （`com.geely.appstore.APPSTORE_PROVIDER` 普通权限），桌面按包名匹配后
  用 APK 自己的名称与图标显示。同 EasyDash / lynk-music 的做法，不 root、不改系统分区
- 新增 `LauncherSyncDummy` 空接收器：插入/首次启动时切换其 enabled 状态，
  触发 `PACKAGE_CHANGED` 让桌面重新读取商城表
- 登记跑在后台线程，失败只打 `LynkManagerReg` 日志，不影响应用自身功能

### 修复

- **桌面「我的应用」里图标发虚**：车机屏幕是 160dpi（mdpi），桌面固定按
  `160×160 px` 画应用图标，但 APK 的 `mipmap-mdpi/ic_launcher.png` 只有
  `48×48`，系统按密度取到的就是这张 48px 图，桌面再放大 3.3 倍 → 模糊。
  `mipmap-mdpi` 图标换成 `192×192` 高清版本（与 xxxhdpi 同一张），
  桌面正常缩小到 160px 显示，文字和渐变边缘恢复清晰
- `lynk-music` 的图标是 192dp 矢量所以没这问题；PNG 分密度打包的图标在
  mdpi 车机上都会中招

### 文档

- `README.md` 新增抖音号（`03lynk`）与 QQ 交流群（`LYNK++`）二维码

### 说明

- 安装后需**启动一次**应用（`Application.onCreate` 才会执行登记）；
  日志 `LynkManagerReg: register com.duan.lynkmanager inserted=true` 即为成功
- 桌面 `IconCacheUtils` 会缓存旧图标位图：覆盖安装后要重启一次桌面
  （`adb shell am force-stop com.android.launcher3` 再回桌面）或重启车机，
  桌面才会重新从 APK 读取 mdpi 的 192px 图标；实测装完未重启桌面时
  图标与修复前逐像素相同，重启后清晰度 7.57 → 9.28

## 1.1.3 — 2026-12-20

### 修复

- **iPhone 局域网传文件完整适配**：
  - 上传页 `input[type=file]` 取消 `accept` 属性并改为透明铺满选区（直接命中用户手势，解决 iOS 文件选择器置灰或点不动的问题）
  - 多批次选包不再清空旧 `input.value` 或将其移出 DOM，改为原地降层保留并新建空 `input`（避免 iOS Safari 使已有 `File` 句柄失效）；上传期间同时摘除 `<label for>` 与拦截点击防止穿透重选
  - 修复前端在 `HTTP 413` / `SKIP` / `ERROR` 响应下陷入无限重传死循环的问题，失败中止时不将进度条假置为 100%，并将进度日志改为单行原地刷新
  - 服务端支持 `Transfer-Encoding: chunked`，改用流式解码与 128 KB 滑动缓冲直接落盘（上限 1 GB），消除整包缓冲进堆内存导致的 OOM 风险
  - 兼容 iOS 空 `filename`、无扩展名、`.bin`、`.apk.1` 等命名以及 RFC 5987 `+` 号 / 大小写参数；落盘前增加 0 字节、ZIP 魔数与 `AndroidManifest.xml` 内容校验兜底
  - 消除并发上传 `rejectedNames` 与重名写入竞态，补充 Socket 读超时、`HEAD`、`OPTIONS` 与 `Expect: 100-continue`
- **后台传文件与热点生命周期对齐**：将 `SimpleHttpServer` 与 `WifiDirect` 托管进 `TransferService`，返回主界面不再误关热点或泄漏端口；修复 `WifiDirect.onStopped()` 未清凭据与权限异常捕获
- **重启车机后 ADB 指示不准**：四项（厂商开关明确为 1、adbd 在跑、`sys.usb.config` 与可读时的 `persist.vendor.usb.config` 均带 adb token）全满足才显示「已通」；单击直接列出缺项，长按按是否真通决定开关方向；开机进软件与开关后延迟两次刷新
- **开机自动开 ADB 不生效**：`BootReceiver` 补写 `sys.usb.config=adb` 让 init 当场重配 USB gadget，改用 `goAsync()` 在后台线程执行

### 改进

- 车机开热点状态与上传页补充 iPhone 连接提示（弹「无互联网连接」选「继续使用无线局域网」、允许「本地网络」权限、传大包保持亮屏）
- 异步化 `MainActivity.toggleAdb` 阻塞调用并清理冗余方法与 Lint 警告

## 1.1.2 — 2026-12-03

### 新增

- 应用操作菜单加「打开」：点卡片后第一项即可启动该应用。
  用 `getLaunchIntentForPackage` 拿应用自己的启动入口，比硬拼 `ACTION_MAIN` Intent 可靠；
  没有界面的服务类应用会提示「没有可启动的界面」而不是报错

### 移除

- 授权引导弹窗去掉二维码：LynkAdbTool 已提供「⚡ 一键授权 Lynk 管家」按钮，
  手机扫码再发到电脑粘贴这套流程成了多余的一步。弹窗现在只保留命令文本，
  方便手动执行或核对包名与权限名

### 改进

- 应用操作菜单的分发从「按下标判断」改为「按名称匹配」，
  以后增删菜单项不会因为下标偏移而派发出错
- 菜单项顺序：打开 / 强制停止 / 卸载 / 导出 APK / 应用详情
  （系统应用无「卸载」项，与原逻辑一致）

## 1.1.1 — 2026-11-29

### 修复

- 安装结果语义修正：`STATUS_SUCCESS` 只代表会话提交成功，真正装完以 `PACKAGE_ADDED` / `PACKAGE_REPLACED` 为准
- 传文件页安装状态跟踪：点安装立刻显示「安装中…」，期间禁止重复点击与删除，90 秒无回传自动解锁
- 安装结果回传加 `sessionId` 校验，避免多任务时旧会话的回传串到新任务上
- 主界面应用图标发虚：改为按 xxxhdpi 加载，并按实际显示像素一次性栅格化（新增 `IconLoader`），不再让 ImageView 二次放大
- 主界面导出的 APK 直接写入 `Download/导出文件`，与「传文件」页显示的位置一致，不再依赖下次进入传文件页时迁移

### 新增

- 首次授权引导弹窗加入二维码：扫码得到用 `&&` 合并成一行的授权命令，复制后一次粘贴执行，避免手抄和换行被吞（新增 `QrUtil`）
- 授权弹窗去掉「复制命令」按钮：车机上复制了没有终端可粘贴，改为只展示命令文本与二维码
- 安装权限自检条：appops 被设为 deny/ignored 时提示修复命令
- `AppListAdapter` 的图标兜底也走高清加载

### 文档

- README 清理失效条目、补充目录结构与适用范围说明、新增更新日志入口
- 新增本文件

## 1.1.0 — 2026-11-17

- 新增文件管理器：浏览、进入/返回、新建、重命名、删除、复制、移动、安装 APK、打开、详情、U 盘探测
- 新增首次启动「用户协议与免责声明」页
- 新增「卸载管家」：清理下载目录与缓存后拉起系统卸载
- 顶栏常用按钮左移，适配驾驶位操作

## 1.0.2 — 2026-11-16

- 精简 README、扩充免责声明、清理冗余文件

## 1.0.1 — 2026-11-13

- 对外发布版本号重置为 1.0.1（versionCode 28）
- 修复应用列表偶发空白；应用内直接开关 ADB

## 1.0.0 — 2026-11-12

- 首个版本：应用列表、ADB 开关、局域网传文件、无障碍安装助手
