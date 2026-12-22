# -*- coding: utf-8 -*-
path = "IOS_CHANGES.md"
s = open(path, encoding="utf-8").read()
addition = """
## 8. 界面重做（本轮）

按 `design/teledrive-app/` 的设计稿把 iOS 端重做了一遍，视觉上从系统默认的 List 样式换成一套统一的「塑封档案」风格：

- 新增共享主题 `AppTheme.swift`：纸白背景 + 白卡片 + 钴蓝主色，`TD` 调色板、`tdCard()` 卡片修饰器、`TDIconBadge`、`TDPill`、`TDSectionHeader`、`TDTitle`、`TDBrandMark`。
- 新增底部悬浮标签栏 `MainTabsView.swift`：驱动器 / 文件 / 图库 / 设置 四个标签，各带自己的导航栈；登录完成后 `RootView` 直接进入该结构，未登录仍走原来的登录流程。
- 首页（驱动器）重写：品牌栏、大标题 + 说明、「全部文件」深色档案卡（总文件数 + 密钥备份圆环）、驱动器卡片（频道封面 / 当前标记 / 长按重命名与删除）、虚线边框的「连接新的驱动器」、本机快捷卡（上传任务 / 已下载）。
- 新增「设置」首页 `SettingsHubView.swift`：Telegram 账户卡、安全与加密（上传前加封条开关、密钥备份）、网络（代理入口 + 滑动预取开关）、存储与回收（已下载、上传任务），下方各细节页继续以 sheet 打开。
- 「文件」和「图库」标签直接展示第一个驱动器（`model.drives.first`）的对应页面，没有驱动器时给出空状态说明。
"""
if "## 8. 界面重做" not in s:
    s = s.rstrip() + "\n" + addition
    open(path, "w", encoding="utf-8", newline="\n").write(s)
    print("appended")
else:
    print("exists")
