# 发版流程（SOP）

车机 3D 车况（`com.ljone.car3d`）每次发版都按这个流程走。

## 硬性规矩

**自动发布（用户 2026-12-16 定）：发版全程自动，不再逐次弹窗确认、不再单独询问是否推送线上。**

具体做法：
1. 改完代码 → 在 `CHANGELOG.md` 顶部写好本次的更新日志（build 号由发版脚本自动 +1，无需手改）；
2. 运行 `node tools/release.mjs --preview` 自检版本号与日志内容无误（仅自检，不再弹窗给用户确认）；
3. `node tools/release.mjs --test`（测试通道）或 `node tools/release.mjs`（正式通道）：同步日志 + 构建 + 暂存；
4. 构建成功 → 立即用站点部署工具发布到线上 → 验证线上版本文件与 APK 与本地暂存一致。

**写完日志即发、发完即上线。** 日志按下面的写法规范写即可，无需等用户确认。用户若事后要改日志措辞，改完 `CHANGELOG.md` 用 `node tools/release.mjs --changelog-only` 重新同步即可（只更新日志、不重新构建 APK）。

### 更新日志的写法

- 口吻要和前面的历史日志**一致**：说"用户能看到什么变化"，**不列技术细节**（不要写"小球尺寸""渐变角度""行高 1.15→1.5"这类实现细节）；
- **正式、简洁**（用户 2026-11-03 要求）：书面语短句，不用「去掉了」「这一样式」等口语，不列样式清单、不写括号补充说明，一条一句话；
- 一条一件事，通常 2～4 条；
- 格式：`- 说明文字`（CHANGELOG.md 里用 `-`，脚本会转成 `changelog.txt` 里的 `·`）。
- **正式版更新日志只写相对上一个正式版的新增与修复**（面向正式版用户）；测试期间的迭代修复不写进来。
- 测试过程条目行首加 `[测试] `：只进测试通道的 `changelog_test.txt`，正式版 `changelog.txt` 会过滤掉。

反例（v0.5.45 初稿，被用户指出"和前面的日志不一样"）：

```
- 车漆小球尺寸与选中光晕对齐，说明文字行高、开关和滑块阴影、卡片渐变角度同步
```

正例（改写后）：

```
- 车漆色板尺寸与选中光晕同步网页版
```

## 版本号规则

- 版本号**只在 `AndroidManifest.xml` 写一处**（`versionCode` + `versionName`），其余全部由 `tools/release.mjs` 同步；
- SemVer：PATCH = 修复/微调，MINOR = 新功能，MAJOR = 大改；
- `versionCode`（build 号）由发版脚本每次构建自动 +1 并写回 `AndroidManifest.xml`：测试版/正式版共用递增序列，**正式版 build 必然大于此前测试版**（测试版用户切正式通道也能收到正式版更新）；**不要再手动改 versionCode**；
- **正式版发布过的 versionName 不能再用于新的测试版**：例如 0.8.8 正式发布后继续改动，先把 `versionName` 升到下一个（0.8.9），在 `CHANGELOG.md` 顶部新增 `## v0.8.9` 段，再发测试版（发版脚本会拦截并报错提示）；
- `tools/release.mjs` 会校验 `AndroidManifest.xml` 的版本号与 `CHANGELOG.md` 顶部段落一致，不一致直接报错退出（防呆）。

## 更新日志

- **`CHANGELOG.md` 是唯一来源**，格式：

  ```markdown
  ## v0.5.45
  - 第一条改动
  - 第二条改动
  ```

- `changelog.txt` 由脚本自动生成（首行版本号 + `· 条目`，保留最近 6 个版本），**不要手改它**；
- App 的更新弹窗和网页下载页读的都是 `changelog.txt`。

## 完整命令

```bash
cd /d/car3d_baseline

# 1) 改代码后（若升级 MINOR/PATCH 则改 AndroidManifest.xml 的 versionName；versionCode 由脚本自动 +1）

# 2) 在 CHANGELOG.md 顶部写本次日志

# 3) 自检版本号与日志（无需弹窗确认）
node tools/release.mjs --preview

# 4) 同步日志 + 构建 + 暂存到部署目录（测试版加 --test）
node tools/release.mjs          # 正式通道
node tools/release.mjs --test   # 测试通道

# 5) 立即部署到线上（WorkBuddy 站点部署工具，目录见脚本里的 DEPLOY_DIR，
#    userAskedToPublish: true）——构建完无需再问，直接发

# 6) 验证：线上对应通道的版本文件与 APK 与本地暂存一致
```

## 部署目录

`D:/Program Files/WorkBuddyCache/UIPlus-Web卡片/output/UiPlus-3DCar-APK/car3d`

暂存后应含：`3D车况 v<版本>.apk`、`latest.apk`、`version.txt`（第1行版本名、第2行 versionCode）、`changelog.txt`、`index.html`（下载页）。

## 线上链接

`https://car3d-apk.app.workbuddy.host/?sharecode=AY7S4GPRRP`

- 站点**启用了分享码保护**：直连任何资源都是 403，**必须带 `?sharecode=AY7S4GPRRP`**（App 内 `Updater` 的 URL 已带）；
- 部署用 WorkBuddy 的站点部署工具，`userAskedToPublish: true`；
- 部署偶尔会报「端口 3000 未在 60 秒内就绪」，是平台瞬时故障，**直接重试**即可。
