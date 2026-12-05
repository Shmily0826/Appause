# Privacy Policy

[English](#english) | [简体中文](#中文简体)

## English

### Website source counters

The landing website counts page loads and download-link clicks by Reddit, V2EX,
or unknown source. Only aggregate counts are stored; no cookies, browser storage,
IP addresses, full referring URLs or device identifiers are stored by this feature.
These counts include repeat visits and are not installation or unique-user counts.
Hosting providers may process ordinary network requests under their own policies.
This website feature does not add any network requests to the Android app.

网站来源统计：落地页按 Reddit、V2EX 或未知来源累计页面访问与下载链接点击。
本功能不保存 Cookie、浏览器存储、IP、完整来源网址或设备标识；重复访问也计数，
不能作为安装量或独立人数。托管服务商仍按其政策处理普通网络请求。Android 应用不增加联网行为。

**Effective date:** 2026-07-29
**Last updated:** 2026-12-05
**App:** Appause (Android)

[Read this policy on the website](https://shmily0826.github.io/Appause/privacy-policy.html).

### What we collect

Your app groups, cooldowns, and usage stats are stored **on your device**.
A feedback report you choose to send may include group names and app package names
from the preview described below.

- There is no account, no login, and no registration.
- The app makes **no network requests during normal use** — no analytics, no
  crash reporters, no advertisements, and no third-party SDKs.
- Pro uses the network only when you explicitly start the one-time trial or
  activate lifetime access. The app sends a device fingerprint (a SHA-256
  hash of an on-device key) to the activation server, which returns a signed token.
  The server keeps that fingerprint together with the trial or redemption time, the expiry time, and the license status, so each device gets one trial and each code binds to at most 3 devices. The fingerprint is generated on your device and contains no name, phone number, or hardware serial, but it stays the same until Appause is uninstalled, so it is a pseudonymous device identifier. Trial and redemption requests exclude your groups, stats, and app usage. The token is **verified on your device** and stored locally.
  The seven-day trial starts only after the first successful start and cannot
  be restarted on that device. Lifetime activation remains code-based. Appause
  does not auto-refresh or perform background license checks. No browsing
  history, messages, or app usage is sent.
- Feedback is sent **only when you choose to** (Settings → Feedback). The app
  never sends anything automatically. Before sending, it shows the message,
  optional contact detail, device/app metadata, and a diagnostic snapshot. The
  snapshot can include service and permission state, recent foreground and
  interception state, configured group names, and package names in those
  groups. It does not include screen content, messages, account information,
  or a chronological usage history. "Send via Appause" transmits the displayed
  information to our Cloudflare Worker; email and GitHub options send the same
  displayed report through the app you choose.
- The activation server also keeps an aggregate count of requests to a download
  endpoint. It stores only a total. GitHub and download mirrors provide separate
  file download counts. These figures can include repeat requests or downloads
  and cannot establish how many people installed Appause.
- All configuration (your app groups, cooldowns, and usage stats) is stored
  **locally** in an on-device database (Room) and preferences store (DataStore).

### How the Accessibility Service is used

Appause uses Android's AccessibilityService **only** to detect which app is
currently in the foreground, by reading its **package name**.

- `canRetrieveWindowContent` is set to `false`. We do **not** read your screen
  content, do **not** take screenshots, and do **not** record anything you type
  or see.
- We only use the package name to decide whether to show the pause screen for a
  group you configured.
- Appause excludes itself, the system launcher, and system UI from interception.

This is an **accessibility / habit-forming feature**, not a monitoring or
security tool.

### Permissions

| Permission | Why it is needed |
|------------|------------------|
| AccessibilityService | To detect the foreground app by package name (as described above). |
| Display over other apps (`SYSTEM_ALERT_WINDOW`) | Optional compatibility fallback. Appause normally uses an accessibility overlay that does not require this permission. If the pause screen does not appear on a device, enabling this permission allows the application-overlay fallback. It never reads or records what is underneath. |
| Foreground Service | To keep foreground-app detection running while the device is in use. |
| POST_NOTIFICATIONS (Android 13+) | To show the persistent "detection active" notification. |
| INTERNET | Used when you start the Pro trial, redeem a code, or choose "Send via Appause" for feedback. License verification happens on your device. |
| Usage Access (`PACKAGE_USAGE_STATS`) | To confirm which app is genuinely on screen before showing the pause screen — this is what stops a media app's notification (e.g. a video playing in the shade) from triggering the pause by mistake. The query is local; no usage data ever leaves your device. |

### Your control over data

- Your groups, cooldowns, and stats live on your device. Clearing the app's data
  or uninstalling the app removes them permanently.
- If you started a trial or redeemed a code, the pseudonymous license record
  described above stays on the activation server; uninstalling does not remove it.
- You can review or delete any group at any time from within the app.

### Children

Appause is not directed at children and does not knowingly collect personal
information from anyone. Apart from the pseudonymous license record created when you
start a trial or redeem a code, and feedback you choose to send, it collects no data.

### Changes

If this policy changes, the updated version will be posted in this file in the
project repository.

### Contact

Questions or concerns: open an issue on [GitHub](https://github.com/Shmily0826/Appause),
or email [rng2018520@gmail.com](mailto:rng2018520@gmail.com).

---

## 中文（简体）

**生效日期：** 2026-07-29
**最后更新：** 2026-12-05
**应用：** Appause（安卓）

[在网站阅读中文版隐私政策](https://shmily0826.github.io/Appause/privacy-policy.zh-CN.html)。

### 我们收集什么

应用分组、冷却时间和使用统计都**保存在本机**。如果你主动发送反馈，报告可能包含
预览中展示的分组名称和应用包名。

- 没有账号、没有登录、没有注册。
- 应用**在日常使用中不进行任何网络请求**——没有分析统计、没有崩溃上报、
  没有广告，也没有任何第三方 SDK。
- Pro 只会在你主动开始一次性试用或激活永久权限时联网：应用向激活服务器发送「设备指纹」
  （本机密钥的 SHA-256 哈希），服务器返回经过签名的令牌。服务器会保存这个指纹，以及开始试用或兑换的时间、到期时间和授权状态，用来保证每台设备只能试用一次、一个授权码最多绑定 3 台设备。指纹由 Appause 在本机生成，不包含姓名、手机号或硬件序列号，但在 Appause 卸载前保持不变，所以它是一个匿名的设备标识。试用与兑换请求不含分组、统计或应用使用情况。令牌会
  **在本机校验**并本地保存。7 天试用只从首次成功开始后计时，且同一设备不能重新开始；
  永久权限仍通过激活码获得。应用不会自动刷新或后台联网校验，也不会上传任何浏览记录、
  消息或使用行为。
- 反馈**只有你主动选择时才会发送**（设置 → 反馈），应用不会自动上传任何内容。发送前，页面会展示留言、可选联系方式、设备/版本信息和诊断快照。诊断可能包含服务与权限状态、最近的前台应用和拦截状态、已配置的分组名称及其中的应用包名；不包含屏幕内容、聊天记录、账号信息或按时间排列的使用历史。「通过 Appause 发送」会把页面中展示的内容发到 Cloudflare Worker；邮件与 GitHub 方式会通过你选择的应用发送同一份报告。
- 激活服务器也保留一个下载接口的请求总数，只记录汇总数字。GitHub 和镜像平台分别提供各自的文件下载量。这些数字可能包含重复请求或重复下载，无法确定实际安装人数。
- 你的所有配置（应用分组、冷却时间、使用统计）都**仅保存在本机**的数据库
  （Room）和偏好存储（DataStore）中。

### 无障碍服务（AccessibilityService）的用途

Appause 使用系统的 AccessibilityService，**仅用于**检测当前前台运行的是哪个
应用——通过读取其**包名**实现。

- `canRetrieveWindowContent` 已设为 `false`。我们**不读取**你的屏幕内容，
  **不截图**，也**不记录**你输入或看到的信息。
- 我们仅用包名来判断是否要为你配置的分组显示暂停界面。
- Appause 会自动排除自身、系统桌面和系统界面，不会拦截它们。

这是一个**无障碍 / 习惯养成功能**，不是监控或安全工具。

### 权限说明

| 权限 | 用途 |
|------|------|
| AccessibilityService | 如上所述，通过包名检测前台应用。 |
| 显示悬浮窗 / 在其他应用上层显示（`SYSTEM_ALERT_WINDOW`） | 可选的兼容性备用权限。Appause 通常使用不需要该权限的无障碍覆盖层；如果某台设备不显示暂停页，开启后可以使用普通应用覆盖层作为备用。它不会读取或记录下层内容。 |
| 前台服务 (Foreground Service) | 在设备使用期间保持前台应用检测持续运行。 |
| POST_NOTIFICATIONS（Android 13+） | 显示常驻的"检测中"通知。 |
| INTERNET（联网） | 用于你主动开始 Pro 试用、兑换授权码或选择「通过 Appause 发送」反馈。许可证在本机校验。 |
| 使用情况访问（`PACKAGE_USAGE_STATS`） | 用于在弹暂停前确认真正在前台的 App，避免媒体通知（例如通知栏里正在播放的视频）误触发暂停。该查询完全在本地进行，使用记录不会上传。 |

### 你对数据的控制权

- 你的分组、冷却设置和统计都在你的设备上。清除应用数据或卸载应用会永久删除这些内容。
- 如果你开始过试用或兑换过授权码，上面说的匿名授权记录会保留在激活服务器上，卸载应用不会删除它。
- 你可以随时在应用内查看或删除任意分组。

### 儿童

Appause 不面向儿童，也不会有意收集任何人的个人信息。除了你主动开始试用或兑换时留下的匿名授权记录，以及你主动发送的反馈，它不收集任何数据。

### 变更

本政策如有变更，更新版本将发布在仓库的此文件中。

### 联系方式

如有疑问，请在 [GitHub](https://github.com/Shmily0826/Appause) 提交 Issue，
或发送邮件至 [rng2018520@gmail.com](mailto:rng2018520@gmail.com)。
