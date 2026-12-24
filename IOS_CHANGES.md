# TeleDrive iOS 改动清单

本文记录 iOS 端相对上游（Android/桌面共用 `shared`）所做的全部改动，按功能分组。上游代码在 `shared/src/commonMain` 与 `android/`、`desktop/`，iOS 侧代码在 `shared/src/iosMain`、`iosApp/Sources`。

---

## 1. iOS 工程与构建

- 新增 `iosApp/`（SwiftUI）与 `.github/workflows/ios.yml`：在 `macos-26` 上编译 TDLib（缓存命中时跳过）、`linkReleaseFrameworkIosArm64`、`xcodebuild` 出 **unsigned IPA**，产物上传到 Actions artifact 并发布为 GitHub Release 资产。
- `shared` 增加 `iosArm64` / `iosSimulatorArm64` / `iosX64` 三个目标，`iosMain` 源集手写挂到 `commonMain`（仓库关闭了默认层级模板）。
- `scripts/build-tdlib-ios.sh`：为 iOS 预编译 `libtdjson.a`，CI 按脚本哈希缓存。
- `IOS_BUILD.md`：本地构建与签名说明。

## 2. 跨平台加密（与 Android/桌面逐字节兼容）

- `commonMain` 新增纯 Kotlin 实现：`EncryptedStream`（AES-256-GCM 分块容器，`TDE1` 头、1 MiB 分块）、`AesGcm`、`AesKeySchedule`、`Sha256`（含 PBKDF2-HMAC-SHA256）、`PortablePassphraseKdf`、`PortableKeyBackupCodec`（`TDKB` 备份容器）、`PortableManifestCodec`（caption 里的 `td1:` / `tde1:` 清单）。
- iOS 侧接线：`IosWrappedKeyRepository`（内容密钥用根密钥包裹后落盘）、`RootKeyMaterial` / `RootKeyCredentialCipher`（Keychain + 容器镜像双写）、`IosFileCrypto`。
- 上传可选择加密：加密时以 `.tde` 容器与 `application/octet-stream` 上传，caption 写入清单；下载时按清单解密，**解密成功才显示完成**。
- 设置页：加密开关（无密钥备份时拒绝开启）、密钥备份创建/恢复（口令 ≥ 12 位）。

## 3. 驱动器与文件

- 驱动器列表：本地缓存优先渲染（冷启动不再白屏等待），再按需刷新；支持新建、重命名、删除。
- 新建驱动器：创建频道时带上合法的 `chatLocation`（莫斯科坐标 + 非空地址），修复此前传空位置被 Telegram 拒绝 `ADDRESS_INVALID`、建盘永远失败的问题。
- 文件列表：分页加载、下拉刷新、搜索、网格/列表切换；文件详情页（大小、类型、日期）。
- 文件夹：`#teledrive-folders` 索引消息 + 逐层下钻 + 面包屑导航；在任意子目录里新建文件夹/上传都落在当前目录；支持重命名文件夹、移动文件夹（含其全部子项）。
- 文件操作：重命名、移动到其它文件夹、下载到「文件」App 可访问的目录、删除。
- 回收站：文件与文件夹删除都进回收站（caption 标记），可恢复（文件夹连同子文件一起回来）、可展开查看文件夹内的文件、可清空。
- 图库：按图片/视频聚合浏览，支持缩略图与全屏预览；网格缩略图统一为正方形并居中裁剪（文件网格同样处理），点开大图仍按原比例完整显示。正方形现在由一层灵活的空形状撑开（`Color.clear.aspectRatio(1, .fit) + overlay + clipped`），而不是直接给装着图片的 ZStack 加比例约束——后者会拿图片自身尺寸当理想尺寸，长图会撑出格子、压到相邻缩略图上（上一版就是这个"穿插/覆盖"）。
- 媒体预览：图片/视频/GIF 全屏查看，支持缩放与分享；解密文件在预览前完成解密。
- 媒体预览 · 预加载（最新）：「预加载相邻图片」开关（默认开启）控制看图时是否自动缓存相邻图片。开关现在**就放在图库右上角的菜单里**（`slider.horizontal.3`），设置页里保留同一个开关，两边读写的是同一项设置。开启后，点开、缩放、左右滑动都会顺带取**当前图片左右各一张**（只取各一张，不再整行缓存；视频不预热，避免为大文件白耗流量）；关闭后只有正在看的那一张会下载。修复首次打开不预热、滑动之后才缓存的问题——预热现在由预览页在打开与切换时主动发起，不再依赖分页 TabView 懒加载相邻页的时机；同一文件重复请求不会再弹出「already downloading」错误。
- 上传：进度、队列、取消、重试、断点式分块（TDLib 自带）。
- 索引：一键扫描驱动器，统计文件数与总大小，边扫边更新进度。
- 下载历史：`IosDownloadHistory` 记录已下载文件，失效记录自动清理。

## 4. 登录与连接

- 登录流程：API ID/Hash、手机号、验证码、两步验证密码；验证码错误/过期/需要重发都有明确提示（不再静默挂起）；「返回上一步」立即生效并可重新发送。
- 凭据持久化：API ID/Hash、手机号、数据库密钥存 Keychain，重启后自动恢复登录。
- TDLib 连接池：`applyProxy` / `reconnect` 复用同一实例，换代理不重建客户端。
- 授权状态自检（最新）：握手驱动后主动向 TDLib 询问授权状态最多 8 次（首次 0.5 秒、之后每 2 秒），不再单纯依赖 `updateAuthorizationState` 推送。推送一旦被重放或丢弃，就会停在"正在启动"而账号其实已登录——这是覆盖安装后点"使用已保存的账号登录"卡住的根因。
- 代理（多线路管理，最新）
  - 支持保存**多个**代理配置，每条可命名；
  - 列表中点选即启用，启用后立刻重连 TDLib；
  - 每条可单独「测试」，显示延迟（毫秒）或失败原因（超时 / 拒绝连接 / 需要认证 / 服务器错误，附错误码）；
  - 左滑可编辑、测试、删除；删除当前启用项自动回到直连；
  - 兼容 `tg://proxy`、`t.me/proxy`、`tg://socks`、`t.me/socks` 链接导入；
  - 旧版本保存的单条代理在首次启动时自动迁移进列表。

## 5. 日志与性能

- 未处理 update 不再逐条打印（原先每次启动约 35 行），改为每 500 条输出一次汇总。
- 驱动器文件计数：记账文档（文件夹索引、密钥备份）的数量结果按会话缓存，上传后失效；单次查询超时从 45 秒降到 12 秒，超时只让徽标少减一个，不再拖住整个列表。
- 驱动器刷新：`searchChatsOnServer` 超时不再让整次刷新失败，自动回落到本地已加载的聊天列表。
- 读取驱动器超时（最新）：`fetchDocuments` 的 `searchChatMessages` 单次等待从 90 秒降到 30 秒，超时后不再直接抛 `Timed out after 1m 30s waiting for searchChatMessages`，而是先用 `getChatHistory(only_local)` 读本地库（最多等 8 秒）把已有的消息显示出来，游标保持有效、后续页仍会继续请求；本地也拿不到时才提示「Telegram 没有响应（读取驱动器超时）。请稍后下拉重试。」。搜索结果与「真的没有消息」因此被区分开：空列表只在搜索成功且真的为空时才算"驱动器已到末尾"，避免一次超时就把驱动器误标成"空"。
- 日志文件滚动：单文件上限 + 尾部读取，避免 UI 卡死在巨大的日志上。

## 6. 界面

- 驱动器 → 文件 → 预览 的三级导航；文件夹内继续下钻，顶部面包屑可回跳。
- 底部分段控件切换「文件 / 图库」；回收站与设置从工具栏进入。
- 上传历史页：查看进行中与已完成的上传，可取消、重试、清理记录。
- 设置页：驱动器通道、加密、密钥备份、代理、诊断、浏览方式、版本信息。

## 7. 最新一轮

- 「已下载」列表缩略图：显示真实内容——图片读本机副本做小尺寸缩略图，视频取首帧（`SavedFileThumbnail`），其它类型保留图标。
- 缩略图缓存持久化：iOS 缩略图目录从 `NSCachesDirectory/thumbnails`（系统随时可清）迁到 `Library/TeleDrive/thumbnails`；升级后首次启动会把旧目录里的缩略图一次性拷到新目录。从 Telegram 取回并落盘的缩略图会被保存，下次直接读盘，退出后仍能显示。
- 缩略图加载失败自动重试一次（间隔 0.7 秒），避免刚启动连接未就绪时一次性失败后再也不请求。
- 修复「Unknown remote file」：`resolveFileId` 之前只用 `fileTypeDocument` 调 `getRemoteFile`，而图片/视频在驱动器里是以 `messagePhoto`/`messageVideo` 存的，类型不匹配就返回 null 并抛错；现在按 文档 → 图片 → 视频 → 动图 → 语音 → 音频 依次尝试。
- 错误提示汉化：`ErrorText` 统一把 TDLib / 共享层的英文错误翻成中文（未知文件、超时、代理未就绪、网络、TDLib 错误码等常见项），未知项保留原英文括注；在 `AppModel.lastError` 的 didSet 处统一处理，所有视图的弹窗自动生效。已是中文或自定义文案不受影响。

## 8. 界面重做（本轮）

按 `design/teledrive-app/` 的设计稿把 iOS 端重做了一遍，视觉上从系统默认的 List 样式换成一套统一的「塑封档案」风格：

- 新增共享主题 `AppTheme.swift`：纸白背景 + 白卡片 + 钴蓝主色，`TD` 调色板、`tdCard()` 卡片修饰器、`TDIconBadge`、`TDPill`、`TDSectionHeader`、`TDTitle`、`TDBrandMark`。
- 新增底部悬浮标签栏 `MainTabsView.swift`：驱动器 / 文件 / 图库 / 设置 四个标签，各带自己的导航栈；登录完成后 `RootView` 直接进入该结构，未登录仍走原来的登录流程。
- 首页（驱动器）重写：品牌栏、大标题 + 说明、「全部文件」深色档案卡（总文件数 + 密钥备份圆环）、驱动器卡片（频道封面 / 当前标记 / 长按重命名与删除）、虚线边框的「连接新的驱动器」、本机快捷卡（上传任务 / 已下载）。
- 新增「设置」首页 `SettingsHubView.swift`：Telegram 账户卡、安全与加密（上传前加封条开关、密钥备份）、网络（代理入口 + 滑动预取开关）、存储与回收（已下载、上传任务），下方各细节页继续以 sheet 打开。
- 「文件」和「图库」标签直接展示第一个驱动器（`model.drives.first`）的对应页面，没有驱动器时给出空状态说明。

## 9. 会话恢复（本轮修复）

- 修复「每次重进都先看到登录页、像被退出登录」：冷启动瞬间 TDLib 还没回报授权状态，授权快照是 `UNINITIALIZED`，而 Swift 侧把 `UNINITIALIZED` 与 `WAITING_FOR_PHONE_NUMBER` 都当作 `needsCredentials`，于是先渲染了登录表单，几秒后才被真实状态顶掉。
  - 新增 `AuthSnapshot.isUninitialized`（`IosAppFacade.kt`）；
  - `AppModel` 新增 `hasSavedAccount`（Keychain 里存有 api_id/api_hash 即为 true，登录成功写 Keychain、`forgetSavedAccount()` 时清掉）；
  - `RootView` 在「未初始化 + 有已存账号」时显示启动页 `StartingDiagnosticView`，文案为「正在恢复会话…」；只有 TDLib 明确给出 `WAITING_FOR_PHONE_NUMBER`（且没有已存账号）才进登录表单。


## 10. 主页连接状态与「最近」缩略图条

- 主页深色档案卡新增编辑用的**频道连接状态**行：圆点 + 文案（如「已连接到 Telegram」「正在连接…」「等待网络」），颜色随状态变化（已连接绿色、其余琥珀色），数据来自 `ConnectionSnapshot`（`main.connection.connected` / `label`）。
- 主页新增**「最近」缩略图条**：跨所有驱动器汇总最新的图片和视频（最多 12 个），横向滚动、方形圆角缩略图 + 文件名，点开进入该驱动器文件列表；右上角「图库」跳到图库页。启动后对每个驱动器各加载第一页（命中本机缓存时立即显示，否则后台刷新）。
- 新增 `RecentEntry` / `RecentTile`（`DrivesView.swift`），缩略图复用 `model.thumbnail(for:)` 的持久化缓存与加密锁标记。

## 11. 媒体预览页：相邻缩略图条 + 信息面板

- 预览页底部新增**相邻文件缩略图条**（`filmstrip`）：同一驱动器内前后相邻的图片/视频，当前项高亮，点一下跳过去；每格用 `FilmTile` 按需取缩略图。
- 新增**信息面板**（`PreviewInfoSheet`，从信息按钮弹出）：显示原图宽高、所在目录、存放方式（明文 / 加密加封条）、本机下载路径等；提供**保存原图、分享、重命名、移入回收站**等操作，所有操作都作用于当前文件。重命名会改掉驱动器里这条记录的名字。
- 新增 `PreviewInfoSheet` 中 `sizeText` / `storageText` / `directoryText` / `localPath` 等计算属性，素材尺寸与路径都从当前 `FileSnapshot` / 下载记录里取真实值，不编造。

## 12. 代理测速：延迟 + 下载速率

- 代理卡片新增**下载速率**：每行先显示「延迟 x ms」，测出速率后追加「· 下载 y MB/s」（`ProxyProfileSnapshot.bytesPerSecond`）。设置首页「当前代理」副标题同样附带速率。文件大小统一用 `ByteCountFormatter` 的 `.file` 风格。
- 每行新增一个显式的**「测速」按钮**（之前只有左滑才能测试），测速时该行显示「测速中…」和进度指示。
- 测速流程（`IosAppFacade.testProxyProfile` + `measureSpeedThrough`）：
  1. 先用 `client.measureProxy`（TDLib `pingProxy`）测延迟，延迟失败则停在错误上。
  2. 再**临时切换到该代理**（`settings.setActiveProxyId` + `applyProxyAndReport`），等 `connectionState == READY`（最多 20 秒）。
  3. 从已加载的文件里挑一个本机还没下载过的真实文件（优先 300 KB–30 MB 中最大的），用 `client.downloadDocument` 采样最多 4 秒，按 `bytes / elapsed` 算出速率，随后 `cancelDownload` 停止拉取。
  4. `finally` 里把 `activeProxyId` 恢复为原来的代理并重连。
- 结果保存在会话内 `proxySpeeds`，编辑或删除代理会清掉对应的旧测速结果（延迟也一样）。
- 页面底部说明同步改为：测速会临时切到该线路下载几秒真实文件、测完自动切回；测试期间正在传输的文件会短暂中断。
- 若当前没有可采样的文件、连接在等待时间内未就绪、或下载失败，则只保留延迟结果，不显示速率（不编造数字）。


## 13. 启动卡在「正在恢复会话…」30 秒（本轮修复）

- 现象：每次冷启动都要在「正在恢复会话…」停 ~30 秒才进主界面（设备日志里 `W/IosAppFacade: could not apply the saved proxy | Timed out after 30s waiting for addProxy`，每次启动必现）。
- 原因：`IosAppFacade.start()` 在 `client.start(stored)` **之前**就调了 `applyStoredProxyOnLaunch()`。而 TDLib 实例是在客户端发出第一个请求（`TdJsonTelegramClient.start()` 里的 `getOption("version")`）时才创建的，提前发出的 `addProxy` 没有任何一方应答，只能等 `TdJsonEngine.send` 默认的 30 秒超时；这段时间里授权状态停在 `UNINITIALIZED`，`RootView` 就一直显示「正在恢复会话…」。超时之后 `client.start` 才执行，TDLib 一建起实例，之前那个 `addProxy` 的迟到响应才冒出来（日志里的 `Late response for td-1-1`）。
- 修复（`shared/src/iosMain/kotlin/com/drdisagree/teledrive/ios/IosAppFacade.kt`）：
  - `start()` 里把 `applyStoredProxyOnLaunch()` 挪到 `client.start(stored)` 之后（仍在同一个协程内串行），这样 `addProxy` 发出时 TDLib 实例已经存在、马上能得到应答，保存的代理仍会在会话开始承载流量之前生效；
  - 没有已存凭据的分支不再无条件调用 `applyStoredProxyOnLaunch()`（那个实例还不存在，只会白等 30 秒）；
  - `submitCredentials()` 成功启动会话后补一次 `scope.launch { applyStoredProxyOnLaunch() }`，让「首次登录」路径也能用上保存的代理。

## 14. 底部导航换 iOS 26 液态玻璃；预览翻页与胶片条

- 底部导航条（`MainTabsView.swift` 的 `TDTabBar`）重写：iOS 26 起改用系统液态玻璃——导航条本身与选中块是同一个 `GlassEffectContainer` 里的两块玻璃（`.glassEffect(.regular.interactive(), in: Capsule())`，选中块再叠 `.tint(TD.primary.opacity(0.45))`），选中块在导航条之上移动并随之折射、融合；iOS 16–25 保持原来的白色胶囊与浅蓝选中块（同一套布局）。
- 选中块可拖动：手指按住导航条拖动时，选中块 1:1 跟手，最近的那一栏高亮，松手后弹到该栏并切换；轻点某一栏同样切换（`DragGesture(minimumDistance: 0)` 的高优先级手势；各栏仍是 `Button`，无障碍可用）。去掉导航条背后的不透明底色，让内容可以透到玻璃后面。
- 预览翻页（`MediaPreviewView.swift` 的 `pager`）换成 iOS 17+ 的系统分页 `ScrollView`：`scrollTargetBehavior(.paging)` + `scrollPosition(id:)`，每页与查看器同宽；iOS 16 回退 `TabView(.page)`。之前的分页 `TabView` 会接管翻页的跟手与回弹，且相邻页要等滑到才建。
- 底部胶片条（`filmstrip`）由「只看前后各两张」改为**整个列表横向滚动**（`ScrollViewReader` + `LazyHStack`）：当前格随翻页居中，点格子跳到该页（`jump(to:)`）。
- 图片解码移出主线程（`PreviewPage.present` 用 `Task.detached` + `UIImage.preparingForDisplay()`），换页时不会在首帧阻塞。
- 说明：本次改动只能经 CI 编译验证，未在真机 iOS 26 上核验液态玻璃的实际观感。

## 15. 图库查看器的翻页顺序与图库网格不一致（本轮修复）

- 现象：在图库里点开一张图翻页时，前后顺序和图库网格里的排列对不上。
- 原因：网格把文件按「拍摄日」（有 `createdAtSeconds` 用它，否则用消息日期）分天、天与天从新到旧、同一天内也按拍摄时间从新到旧；而查看器拿到的是 `IosAppFacade.galleryFiles` 返回的原始列表，那份按消息日期 `dateSeconds` 排序——「早拍晚传」的照片在两处排的位置自然不同。
- 修复（`iosApp/Sources/GalleryView.swift`）：新增 `orderedFiles`——把 `days` 展平（天从新到旧、同一天内从新到旧）后交给 `MediaPreviewView(files:start:)`。点到的格子与打开的页现在是同一项、同一顺序，胶片条也随之按图库顺序排列；Kotlin 侧排序未动（那天分组要用用户日历，只能留在 Swift 里做）。

## 16. 底部导航改用系统原生 TabBar（iOS 26 液态玻璃 / 透镜拖动）

- 根因：`iosApp/Resources/Info.plist` 里有 `UIDesignRequiresCompatibility = true`，它让 iOS 26 按旧版（非液态玻璃）外观绘制整个 App；同时第 14 节把底栏换成了自绘的 `TDTabBar`（`safeAreaInset` + `Capsule`/`glassEffect`），系统自带的液态透镜与拖动切换因此看不到。
- 改法（`iosApp/Sources/MainTabsView.swift`）：
  - 删掉 `TDTabBar`（保留 `MainTab` 与四个页面的 `NavigationStack`），底部改由系统 `TabView` 承载：iOS 18+ 用 `Tab("驱动器", systemImage: "house.fill", value: MainTab.drives) { … }` 四条，选中状态仍是 `@State tab: MainTab`，主页快捷入口的 `tab = .settings/.files/.gallery` 不变；
  - iOS 26 再加 `.tabBarMinimizeBehavior(.onScrollDown)`（滚动时收起为图标），iOS 18–25 只加 Tab；iOS 16–17 回退 `TabView` + `.tabItem` + `.tag` 的同四栏；
  - 去掉 `safeAreaInset(edge: .bottom)` 的自绘底栏与容器级 `.background(TD.bg.ignoresSafeArea())`：TabView 自己处理底部安全区，各页根视图本来就有自己的背景；
  - 底栏的外观与交互全部交给系统：液态玻璃、选中项透镜、按住拖动选中项并在松手时切换都是系统 TabBar 自带行为，App 里不再有任何 `Capsule`/渐变/模糊/手写动画去模拟它（第 14 节里自绘的玻璃底栏与本条冲突，以本条为准）。
- `Info.plist` 移除 `UIDesignRequiresCompatibility`。
- 说明：`.preferredColorScheme(.light)` 保留——这套配色是固定浅色设计（`TD.bg` 等没有深色变体），系统 TabBar 因此拿到的是浅色材质；未做深色主题。改动只能经 CI 编译验证，未在真机 iOS 26 上核对拖动透镜的实际观感。

## 17. 预览页不能翻页 / 胶片条跑到屏幕中间 + 启动闪诊断页（本轮修复）

- 现象一：图片查看页的大图左右滑不动，只有底部小预览图条能滚；胶片条不在底部，缩略图横在屏幕中间、下方全黑。
- 根因（`iosApp/Sources/MediaPreviewView.swift`）：第 14 节把 `filmstrip` 改成横向 `ScrollView` 后没给它高度。它和 `Spacer` 都是弹性子视图，`VStack` 把空余高度对半分——这条 `ScrollView` 因此撑到半屏，缩略图在其内垂直居中；它又位于 `ZStack` 里 `pager` 之上，横向拖动全被它接走，分页 `ScrollView` 收不到手势。
- 修复：
  - 胶片条改用 `GeometryReader` 量宽，外层 `.frame(height: FilmTile.side + 8)`（60 pt）固定高度 → 回到屏幕底部一条，其余屏幕归还 `pager`；
  - 横向内边距 `max(16, (宽度 - 52) / 2)`，首尾两格也能滚到正中，`scrollTo(index, anchor: .center)` 对整条列表都成立；
  - 格子边长提为 `FilmTile.side` 常量，条高与格子不再各写一个数；
  - 翻页自动居中跟随、点格子跳页、高亮描边只画在当前格上，均照旧；其它页面未动。
- 现象二：启动时闪一下「正在恢复会话…」的诊断页。
- 根因（`iosApp/Sources/RootView.swift`）：`auth.isUninitialized && hasSavedAccount` 时渲染 `StartingDiagnosticView`，TDLib 回到 Ready 前那一瞬就画了出来；第一帧（`auth` 仍为 nil）同样落到诊断页。
- 修复：恢复会话期间、以及启动第一帧（尚无状态也无错误）渲染 `Color(.systemBackground)`，与 `UILaunchScreen` 的空白启动屏一致，`auth.isReady` 后直接进 `MainTabsView`；仅当 `model.lastError != nil`（facade 都没建起来）才显示诊断页与日志入口。

## 18. 预览页大图被胶片条压住 + 已下载的图片打开仍「加载中」（本轮修复）

- 现象一：大比例（竖长）的图片在预览页底部被胶片条盖住。
- 改法（`iosApp/Sources/MediaPreviewView.swift`）：`filmstripInset = FilmTile.side + 8 + 6`（条高 60 + 底部 6）在有多张时传给 `PreviewPage`，图片与视频播放器 `.padding(.bottom, bottomInset)`，媒体区域底边停在胶片条上沿；只有一张（无胶片条）时为 0。
- 现象二：本来已下载/缓存过的图片，打开一直「正在下载…」；左右滑一下会显示，退出再打开又变回加载中。
- 根因（设备日志）：`cannot move ……/downloads.json.<随机>.tmp into place` / `could not record the download`，下载记录写盘反复失败——`ByteFile.writeBytes` 用固定名 `<path>.tmp`，几个下载同时在 IO 线程收尾时互相抢占同一个临时文件（先完成的 rename 走了它，后一个 rename 失败）；`IosDownloadHistory` 的「读→改→整文件写回」也没有锁，两个完成事件会互相覆盖。记录丢了以后 `prepareView` 找不到路径，只能重新下载。
- 修复：
  - `ByteFile.kt`：临时文件名改为 `<path>.<6 字节随机 hex>.tmp`（`Arc4RandomSource`），并抽出 `listFileNames` 供兜底查找用；
  - `IosDownloadHistory.kt`：`load/record/forget/clear` 全部经 `NSLock`（`withLock { loadLocked() }`），整段读改写变成原子；
  - `IosAppFacade.kt`：下载记录同时写 `localPath`（以后可只靠它打开）；`prepareView` 的候选路径依次为 存名路径 → 记录里的绝对路径（仍存在才用）→ 内存下载状态 → `findDownloadedCopy`（按文件名或 `" (n)"` 副本形状在下载目录里找）；`attachDownloaded` 用同一套 `readablePathOf`，列表也不会再误报「未下载」；删除保存文件时 `savedCopyPaths` 会把两处副本都清掉。
- 说明：编译与运行表现只能经 CI + 真机确认；日志分享入口（设置页「分享日志文件」、引擎日志页左上角「分享」）为本轮同时新增，方便再把设备日志发回来。

## 19. 照片打开一直「正在下载…」/ 翻页跳格 / 重进后变回未下载 / 图库日期（本轮修复）

- 下载（`shared/.../tdjson/TdJsonTelegramClient.kt`）：
  - `downloadDocument` 改为常驻订阅 `updateFile` 更新（`Channel`）+ 2 秒轮询兜底；旧实现每 1.5 秒新建一次 collector，漏掉的更新永久丢失，进度卡住即不结束；`downloadFile` 请求超时不再等于失败（TDLib 可能已接受，事件照常到来），只有明确的 `error` 才中止；
  - `resolveFileId` 先查已学到的数字 file id（`toRemoteDocument` 解析消息时记住），没有才对六种内容类型各试一次 `getRemoteFile`，每次限 10 秒且失败不致命（旧实现六次 30 秒串行超时才会报「Unknown remote file」）；`getFile` 超时也不再拖垮整个下载。
- 预览（`iosApp/Sources/MediaPreviewView.swift`）：`resolve()` 会等待已在进行的下载（"already downloading" 不算失败），共等约 300 轮并在失败后每 10 轮重新发起一次 `download`，不再第一轮无果就停在「正在下载…」。
- 翻页：iOS 17+ 的 `scrollTargetBehavior(.paging)` 会带着惯性一次越过好几页，改为 `.viewAligned(limitBehavior: .alwaysByOne)`（一次手势最多一页），与 iOS 16 的 `TabView` 分支行为一致。
- 「退出重进还是加载中」：设备日志显示下载历史跨安装保留，而 `documents/TeleDrive` 里的文件随安装消失（容器 Documents 随 App 一起被替换，Library 保留）。`IosStorageDirectories.downloads` 改到 `root/downloads`（与密钥、缓存同级的持久目录）；`start()` 里先把旧 `documents/TeleDrive` 的文件 `rename` 进新目录（失败退回复制，目标已存在则丢弃旧副本）；`logHeader` 增加 `# saved downloads` / `# download records` 两行，下次日志可直接看出是否是记录与文件对不上。文件不再出现在「文件」App 的 TeleDrive 目录（日志导出仍在 Documents）。
- 图库日期（`iosApp/Sources/TeleDriveApp.swift`）：相册选图走 `PhotosPickerItem`，写出的临时文件创建时间是上传那一刻，所以图库总归到「今天」。上传前用 item 的 `itemIdentifier` 取 `PHAsset.creationDate`（需相册读取授权，Info.plist 已有 `NSPhotoLibraryUsageDescription`），把拍摄日期作为 `createdAtSeconds` 传给上传，manifest 的 `ct` 与图库分组因此按拍摄日；取不到或拒绝授权时回退到文件自身日期（与「文件」导入一致）。

## 20. 预览翻页跳页 / 图片一直转圈（本轮修复）

- 现象：图库点开一张图片只看到转圈（头部序号与文件名都对，但图片不加载）；超轻一划就跳到相隔五六张的图片；退出重进再打开仍是转圈。
- 根因：上一轮把翻页换成了横向 `ScrollView` + `.scrollPosition(id:anchor:.center)` + `.viewAligned(limitBehavior: .alwaysByOne)`。设备上 `alwaysByOne` 并没有限制成一页（Apple 缺陷 FB16443192），而且滚动视图停下的页和绑定里的 `scrolledIndex` 会错位——`index` 已经是对的那张（头部文字由它来），真正占屏的那一页 `isActive` 却是 false，于是它的 `.task` 直接 return、`resolve()` 不跑，只留下默认的 `ProgressView`（没有任何说明文字）。第一下手势把真实停靠页的 id 回写给 `scrolledIndex`，看起来就像"跳了很远"。
- 修复（`iosApp/Sources/MediaPreviewView.swift`）：
  - 翻页改回系统分页的 `TabView(selection: $index)` + `.tabViewStyle(.page(indexDisplayMode: .never))`，去掉 `scrolledIndex`、`pagerContent(_:)` 与 iOS 17/18 的 ScrollView 分支：选中页与屏幕上那一页永远是同一张，一次手势只走一页，`isActive` 必然为 true，当前页自己的 `.task` 会加载；
  - `jump(to:)` 只改 `index`（TabView 会动画过去）；底部胶片条的居中跟随、点选跳转、遮挡避让保持不变。
- 说明：编译与真机行为需 CI + 设备确认；改动只触及 `MediaPreviewView.swift`。
