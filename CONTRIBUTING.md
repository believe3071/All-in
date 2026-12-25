# All-in 协作者工作说明

本文档面向 xunianooo/All-in（Android 应用，包名 com.gaeul.allin）的协作者及其 Agent。仓库所有者是 xunianooo（Gaeul）。请严格按以下规则工作。

## 协作者的权利

- 可以：向仓库推送自己的分支、提交 Pull Request、提 Issue、评论和参与讨论、Review 他人的 PR；PR 经批准合并后，可自行触发发版工作流发布正式版（见「发版流程」），并编写更新日志。
- 不可以：直接推送或强推 main 分支、删除 main、移动或删除已有 tag、删除已发布的 Release 或替换其附件（仅可编辑 Release 说明文字）、修改仓库设置、管理协作者。
- main 分支受保护：所有改动必须经 PR 合并，必须获得所有者批准（CODEOWNERS 审核，所有者已授权 Muse 代审代批代合并），新推送会使已有批准失效，PR 评论必须全部解决后才能合并。已有 tag 受保护不可移动/删除，保证历史版本可回退。

## 提交代码的流程

1. 从最新 main 拉分支，分支名用 feat/、fix/、docs/、refactor/ 等前缀加简短英文描述，如 fix/trae-ua-header。
2. 只做与任务相关的改动，不要夹带无关重构；不要提交任何密钥、令牌、真实账号凭据或签名材料。
3. 修改 .github/workflows/、CODEOWNERS、签名与发版相关文件前，必须先在 Issue 中说明并取得所有者明确同意；不得削弱签名指纹校验、不得把 Secrets 外带到日志或外部地址。
4. 提交前自测（JDK 17、Android SDK 37）：
   - ./gradlew offlineTests --no-daemon
   - 涉及面板改动时运行 node scripts/run-dashboard-regressions.cjs
   - ./gradlew assembleDebug --no-daemon 确认能构建
5. 开 PR 到 main，标题简明，说明必须包含：改动目的；新加了什么、改了什么、减少/删除了什么（文件与功能层面）；测试结果（实际跑了什么、结果如何，没跑的如实说明）；风险与未验证项；关联 Issue 编号。这份说明也是后续更新日志的素材，请写完整。
6. 收到 Review 意见后在同一分支继续提交修复并回复每条评论；不要新开 PR 替代。无重大问题的 PR 会被批准并以 merge commit 合并（不要 squash），合并后删除自己的分支。

## 构建说明

- Debug 包：./gradlew assembleDebug
- 无签名 Release 包仅供自测验证：./gradlew assembleRelease -PunsignedRelease
- 正式包使用所有者的正式签名（证书 SHA-256：34618e7f2f748fb81c4a524f445233a35344c29e39f289f4f4e8e9e9e8442443），签名已放入仓库 Actions Secrets，由发版工作流使用；协作者不要索取、导出或外带签名材料。未签名、调试签名或异签名的 APK 用户无法覆盖更新，严禁作为正式版发布。
- 版本号在 app/build.gradle 的 versionCode / versionName；发版工作流会在构建时自动递增 versionCode 并生成带运行序号的 versionName，非发版 PR 不要擅自升版本号。

## 发版流程（协作者可自主发包）

1. 确认要发布的代码已全部合并进 main。PR 审核通过并合入 main 即构成对该次审核覆盖的 main 提交的发版许可，指定发版维护者（believe3071）可自行发布，无需逐版申请；若所有者或 Muse 明确暂停发版，或待发布 SHA 包含未确认的变更，应先核实放行范围。
2. 打开仓库 Actions 页，手动触发 **Build signed APK** 工作流。触发时在 `release_notes` 输入框填写更新日志（见下），必填、不得留空或纯空白。只能从 main 分支触发正式发版工作流；`Verify only` 默认勾选（只验证不发布），正式发版时取消勾选。正式签名只存在于受保护环境 `release-signing`（仅 main 可用），仓库级签名 Secrets 已删除。
3. 工作流会自动：跑签到专项测试、递增版本号、用正式签名构建、校验包名与证书指纹、创建 tag 并发布 GitHub Release 并上传 APK。
4. 发版后确认 Release 页面附件齐全、能正常覆盖安装；有问题立即在 Issue 中报告，不要删除已发布的 Release/tag 或替换其附件（说明文字可补写修正）；已开启 Immutable Releases，正式发布后附件不可替换，修复走新版本。

## 更新日志怎么写

协作者负责编写更新日志，三个位置都可以写，以发版时填写为准：

- **发版时**：触发工作流时在 `release_notes` 里填面向用户的更新说明，按「新功能 / 修复 / 注意事项」组织，写清用户能感知到的变化，不要只写提交信息。
- **发版后**：可编辑 Release 说明补写或修正。
- **PR 里**：PR 说明中的新加/修改/减少清单会被用来核对更新日志是否完整。

## 沟通约定

- 需要所有者决策时在 Issue/PR 中 @xunianooo 并说明选项与你的建议。
- 发现安全问题（凭据泄露、鉴权绕过等）不要公开细节，先私下联系所有者。
- 不确定的改动先开 Issue 讨论，不要直接大改。
