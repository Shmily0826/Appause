# Appause 发版清单（Release Checklist）

每次发版以 GitHub 最新公开版和本次候选 APK 为准。在当次 GitHub Release 中记录版本、
安装包 SHA-256、已验证的场景与未测范围。

## 1. 版本与构建配置

- [ ] 核对 GitHub 最新公开版的版本号，更新 `app/build.gradle.kts` 中的 `versionName`，并将 `versionCode` 增至高于上一公开版
- [ ] minSdk 26 / targetSdk 未被意外改动；新增依赖在 version catalog（`gradle/libs.versions.toml`），未硬编码版本号
- [ ] `./gradlew assembleDebug` 与 `./gradlew assembleRelease` 均通过（需 `JAVA_HOME=D:\Dev-Setup\jdk`）

## 2. 安全与隐私（每次必查）

- [ ] `worker/.dev.vars`（JWT 私钥 + ADMIN_KEY）不在 `git status` 里（`.gitignore` 已修复行尾注释 bug，但要防止未来再犯）
- [ ] `signing.properties` / `*.jks` / `*.keystore` 未被暂存（`.gitignore` 有规则，确认未被 `git add -f` 过）
- [ ] `git log --diff-filter=A -- worker/.dev.vars signing.properties` 为空——历史上从未提交过密钥
- [ ] `canRetrieveWindowContent = false` 仍为 false（`AndroidManifest.xml` 的 service 配置），只读包名
- [ ] 核对没有新增自动上报。反馈只在用户预览报告并主动发送后传出
- [ ] 核对 `PRIVACY.md`、`privacy-policy.html`、`privacy-policy.zh-CN.html` 与实际行为一致，包括新增权限和数据流

## 3. 功能行为确认

- [ ] 拦截链路（`docs/INTERCEPTION_PROTOCOL.md` §7 状态机）没有被本次改动破坏：
      打开 grouped 应用 → 暂停屏 → Continue 进应用 → 退出 3 分钟后 re-arm → 再开再拦
- [ ] Cancel 回到桌面（不是留在目标应用）
- [ ] 应用内切换（相册/分享面板等）不重新弹暂停屏
- [ ] Home/Back/Recents 能正常逃出暂停屏（overlay 不遮三键导航区）
- [ ] 无障碍服务被关闭后，主页出现红色恢复卡片；重新开启后消失（AccessibilityHealthState）
- [ ] 临时通行（5/15/30 分钟）到期后重新拦截
- [ ] Pro 功能（re-remind、自定义文案/理由）在未解锁时正确锁定
- [ ] 中英文（values / values-zh）字符串都补齐，无缺翻译

## 4. 测试门禁

- [ ] `./gradlew testDebugUnitTest` 全绿（数量以当前运行结果为准）
- [ ] 模拟器冒烟：安装 → onboarding → 建组 → 拦截 → 暂停屏操作（每轮发版至少一遍）
- [ ] 真机冒烟（小米 HyperOS 优先）：同上 + P0 导航逃生（Home/Back/Recents 物理按键）
      模拟器结果**永远不得**记为真机结果（历史惯例）
- [ ] 测试结果写进当次发版的 release notes（PASS/FAIL/NOT TESTED，不删旧记录）

## 5. Debug 与 Release 隔离

- [ ] Diagnostics 界面只存在于 debug flavor（`com.appause.android.debug`），release 无入口
- [ ] Pro on/off、Restart onboarding 等测试开关未被接入任何产品流程
- [ ] release 构建不含 debug-only 资源（`3b65b68` 已隔离，改资源后复查）
- [ ] 日志：`AppLogger.d` 的敏感路径（包名决策日志）在 release 可接受（本地 logcat，无上传），但确认没有新增可含个人数据的日志

## 6. 打包与命名

- [ ] `./gradlew assembleRelease` 产出 `app/build/outputs/apk/release/app-release.apk`
- [ ] `python scripts/release/make_release.py` 复制为 `output/Appause-v<版本>.apk`（脚本读 gradle 里的版本号，勿手改名）
- [ ] 核对最终 APK 的包名、版本号和签名，计算该文件的 SHA-256 并写入当次 GitHub Release
- [ ] 手动安装这个最终 APK 做一次冒烟（装的是"用户拿到的那个文件"，不是 debug 包）
- [ ] 旧版本 APK 不再堆积在 `output/`（只留最新 release + 当前 debug）

## 7. 发布物料

- [ ] GitHub Release 的说明写好本版面向用户的变更（不写内部 Task ID）
- [ ] 核对中英文落地页、`assets/landing/release.js`、两个 README 和 `docs/INSTALL.md` 的版本、下载入口及 SHA-256
- [ ] 官网主下载入口指向 GitHub 最新发布页。确认蓝奏云镜像实际可用的版本后再更新镜像说明
- [ ] 核对 `docs/INSTALL.md` 的安装步骤、权限授予路径和使用情况访问说明
- [ ] 应用内 onboarding / About 的版本号显示正确（如有）
- [ ] 截图（`images/screenshots/en/` 与 `images/screenshots/zh/`，会发布到 Pages）与新 UI 一致

## 8. Git 与收尾

- [ ] 工作区干净：`git status` 无未预期的改动；`build/`、`.gradle/`、APK 不入库
- [ ] 提交信息描述 what + why；按 AGENTS.md §10，**commit / push / tag / release 每一步都要用户单独授权**
- [ ] 本阶段的取舍与遗留问题写进当次 release notes
- [ ] （可选）`METRICS.md` 周快照照常更新

## 9. 发布后

- [ ] 记录发版时间与 versionCode，便于回溯 CrashLog / PersistentLog 的用户反馈
- [ ] 检查 GitHub Latest 上的 APK 和中英文官网的下载入口，确认它们指向本次公开版本
- [ ] 遇到 OEM 相关 bug 时：先在 `docs/INTERCEPTION_PROTOCOL.md` §9 找已有风险条目，再开新修复任务
