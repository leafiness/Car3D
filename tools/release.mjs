// 发版脚本：node tools/release.mjs [--preview] [--test]
//   --preview  只打印将要发布的版本与更新日志（不发版），发版前给用户确认用
//   --changelog-only  只按 CHANGELOG.md 重新同步 changelog.txt（不构建 APK、不动部署目录）
//   --test     发到测试通道（version_test.txt / latest_test.apk / changelog_test.txt）：
//              构建时把 Settings.testBuild 默认翻成 true（测试版 APK 装完才走测试通道），
//              且不碰正式通道文件（version.txt / latest.apk / changelog.txt），正式用户不受影响。
//              版本号口径：versionName 保持当前待发布版本（如 0.8.8）；build 号（versionCode）由脚本每次发版自动 +1 并写回清单
//              （测试版/正式版共用递增序列，正式版 build 必然大于此前测试版）。构建期把 build 号拼在语义版本之后
//              （测试版如「0.8.8 (736) 测试版」），应用内「当前版本」、系统应用信息、下载页、更新弹窗、APK 文件名统一带上；
//              不要手改 versionCode，也不要为每轮测试改动 versionName / 新开 CHANGELOG 版本段。
//              更新日志：CHANGELOG.md 顶部只写相对上一正式版的新增/修复；测试过程条目行首加「[测试] 」，只进测试通道、不进正式版日志。
//   不带参数   同步 changelog.txt → 构建 APK → 暂存到部署目录（正式通道）
//
// 流程（详见 RELEASE.md）：
//   1) 改代码 → 2) 在 CHANGELOG.md 顶部写本次更新日志（build 号由脚本自动 +1，无需手改）
//   4) node tools/release.mjs --preview → 把日志给用户确认/修改 → 5) node tools/release.mjs [--test]
//   6) 部署到线上
//
// 关键：CHANGELOG.md 是更新日志的唯一来源，changelog.txt 由本脚本生成（App 弹窗与网页端读它）。
// 版本号只在 AndroidManifest.xml 里写一处，本脚本同步到 version.txt / version_test.txt 与 APK 文件名。

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const HERE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const DEPLOY_DIR = 'D:/Program Files/WorkBuddyCache/UIPlus-Web卡片/output/UiPlus-3DCar-APK/car3d';
const PREVIEW = process.argv.includes('--preview');
const TEST = process.argv.includes('--test');
const CHANGELOG_ONLY = process.argv.includes('--changelog-only');
/** changelog.txt 保留全部历史版本：下载页「历史更新日志」要能查到每一个版本，不再只留最近几个 */
const KEEP_VERSIONS = 999;

const read = (p) => fs.readFileSync(path.join(HERE, p), 'utf8');
const write = (p, s) => fs.writeFileSync(path.join(HERE, p), s, 'utf8');
// 发版时间：写进版本文件第三行（下载页与 App 更新弹窗显示）
const STAMP = (() => {
  const d = new Date(), p2 = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())} ${p2(d.getHours())}:${p2(d.getMinutes())}`;
})();

// ---------- 版本号：只在 AndroidManifest.xml 里写一处 ----------
const manifest = read('AndroidManifest.xml');
const mv = manifest.match(/android:versionCode="(\d+)"/);
const mn = manifest.match(/android:versionName="([^"]+)"/);
if (!mv || !mn) { console.error('✗ AndroidManifest.xml 里读不到版本号'); process.exit(1); }
let CODE = mv[1];
const VER = mn[1];
// 防呆：正式版已发布过的 versionName 不能继续用来发测试版（正式版 0.8.8 发过，下一轮测试应升 0.8.9）
if (TEST && !CHANGELOG_ONLY) {
  let formalVer = null;
  try {
    const first = fs.readFileSync(path.join(DEPLOY_DIR, 'version.txt'), 'utf8').split(/\r?\n/)[0].trim();
    const m0 = first.match(/^(\d+\.\d+\.\d+)/);
    if (m0) formalVer = m0[1];
  } catch (ignored) { }
  if (formalVer && formalVer === VER) {
    console.error(`✗ 正式版已发布过 v${VER}，新的测试版请先把 AndroidManifest.xml 的 versionName 升到下一版本（如 0.8.9），并在 CHANGELOG.md 顶部新增对应版本段。`);
    process.exit(1);
  }
}
// ★ build 号（versionCode）由脚本每次发版构建自动 +1 并写回 AndroidManifest.xml：
//   测试版、正式版共用同一递增序列 —— 正式版的 build 必然大于此前所有测试版
//   （测试版用户把「测试版更新」关掉切回正式通道，也能收到正式版更新）。
//   --preview / --changelog-only 只展示不写盘。
if (!CHANGELOG_ONLY) {
  const next = String(Number(CODE) + 1);
  if (PREVIEW) {
    console.log(`· build 号预览：${CODE} → ${next}（真正构建时自动写入 AndroidManifest.xml）`);
  } else {
    write('AndroidManifest.xml', manifest.replace(`android:versionCode="${CODE}"`, `android:versionCode="${next}"`));
    console.log(`· build 号已自动 +1：${CODE} → ${next}`);
  }
  CODE = next;
}
// 显示用版本名：语义版本 + 通道 + build 号。只用于展示（应用内/下载页/版本文件首行/APK 文件名）；
// 更新判断始终走 versionCode（版本文件第二行，纯数字），不受影响。
const DISPLAY = VER + ' (' + CODE + ')' + (TEST ? ' 测试版' : '');

// ---------- 更新日志：CHANGELOG.md → changelog.txt ----------
/** 解析 CHANGELOG.md：返回 [{ver, items:[...]}, ...]，按文件里从上到下（即新→旧） */
function parseChangelog(text) {
  const out = [];
  const lines = text.split(/\r?\n/);
  let cur = null;
  for (const ln of lines) {
    const h = ln.match(/^##\s+v?(\S+)\s*$/);
    if (h) { cur = { ver: h[1], items: [] }; out.push(cur); continue; }
    if (!cur) continue;
    const b = ln.match(/^\s*(?:[-*·]|\d+[.)])\s+(.*\S)\s*$/);
    if (b) {
      let t = b[1].replace(/^\d+[.)]\s+/, ''); // 兼容无序与有序写法，序号统一由输出时生成
      // 条目以「[测试]」开头 = 测试过程日志：只进测试通道日志，正式版更新日志不收录
      let testOnly = false;
      if (/^\[测试\]\s*/.test(t)) { testOnly = true; t = t.replace(/^\[测试\]\s*/, ''); }
      cur.items.push({ text: t, testOnly });
    }
  }
  return out;
}
const blocks = parseChangelog(read('CHANGELOG.md'));
if (!blocks.length) { console.error('✗ CHANGELOG.md 里没有版本段落'); process.exit(1); }

// 一致性检查：CHANGELOG.md 顶部那段的版本号必须等于 manifest 里的版本号
if (blocks[0].ver !== VER) {
  console.error(`✗ 版本号对不上：manifest 是 v${VER}，CHANGELOG.md 顶部是 v${blocks[0].ver}`);
  console.error('  改一处就行：把 AndroidManifest.xml 的 versionName/versionCode 与 CHANGELOG.md 顶部段落对齐。');
  process.exit(1);
}
// 当前通道可见条目：测试通道=全部（含 [测试] 条）；正式通道=去掉 [测试] 条，只留相对上一正式版的新增/修复
const visibleItems = (b) => b.items.filter(i => TEST || !i.testOnly);
if (!visibleItems(blocks[0]).length) { console.error('✗ CHANGELOG.md 顶部这段还没有正式版条目（[测试] 条不计入正式日志）'); process.exit(1); }

/** 生成 changelog.txt 的内容：取最近 KEEP_VERSIONS 个版本，首行版本号 + 带序号的条目（用户要求日志有序号） */
function buildChangelogText(bs) {
  return bs.slice(0, KEEP_VERSIONS).map(b => {
    const items = visibleItems(b);
    if (!items.length) return null;
    return 'v' + b.ver + '\n' + items.map((i, n) => (n + 1) + '. ' + i.text).join('\n');
  }).filter(Boolean).join('\n\n') + '\n';
}
const changelogText = buildChangelogText(blocks);

// ---------- --preview：给用户确认用 ----------
if (PREVIEW) {
  console.log('════ 本次将发布 ════');
  console.log(`通道：${TEST ? '测试版' : '正式版'}`);
  console.log(`显示版本：v${DISPLAY}（versionCode ${CODE}）`);
  console.log('────────────────────────────────');
  const pv = changelogText.trim().split(/\n\s*\n/);
  console.log(pv.slice(0, 2).join('\n\n'));
  if (pv.length > 2) console.log(`\n… 另有 ${pv.length - 2} 个历史版本，完整内容见 changelog.txt`);
  console.log('────────────────────────────────');
  console.log(`将同步：changelog.txt（保留全部 ${blocks.length} 个版本）`);
  console.log(`将构建：out/3D车况 v${DISPLAY}.apk（构建产物按显示名，暂存时另有规范命名）`);
  console.log(`将暂存：${DEPLOY_DIR}`);
  console.log(`\n确认无误后运行：node tools/release.mjs${TEST ? ' --test' : ''}`);
  process.exit(0);
}

// ---------- --changelog-only：只同步日志，不构建 APK、不动部署目录 ----------
if (CHANGELOG_ONLY) {
  write('changelog.txt', changelogText);
  console.log(`✓ changelog.txt 已同步（${Math.min(blocks.length, KEEP_VERSIONS)} 个版本，全量历史）`);
  process.exit(0);
}

// ---------- 发版：同步日志 → 构建 → 暂存 ----------
const SETTINGS_FILE = 'src/com/x3card/car3d/Settings.java';
const MANIFEST_FILE = 'AndroidManifest.xml';
const TEST_OFF = 'd.put("testBuild", false);';
const TEST_ON = 'd.put("testBuild", true);';

// 测试通道：构建前把 testBuild 默认翻成 true（否则测试版 APK 覆盖安装后仍走正式通道），
// 并把全局版本名直接带上「测试版」字样（设置页、系统应用信息、更新弹窗全都自动跟着显示），构建完都还原
let flipped = false, nameFlipped = false;
if (TEST) {
  let s = read(SETTINGS_FILE);
  if (s.includes(TEST_OFF)) { s = s.replace(TEST_OFF, TEST_ON); write(SETTINGS_FILE, s); flipped = true; }
  else if (!s.includes(TEST_ON)) { console.error('✗ 找不到 Settings.java 里的 testBuild 默认值行'); process.exit(1); }
  console.log('· 测试通道：构建期已把 testBuild 默认翻为 true');
}
// 版本名带 build 号（测试「0.8.8 (736) 测试版」/ 正式「0.8.8 (736)」）：构建期注入、构建完还原。
// 应用内「当前版本」、系统应用信息、APK 文件名自动带上；更新判断仍走 versionCode 不受影响。
{
  const vnOff = `android:versionName="${VER}"`, vnOn = `android:versionName="${DISPLAY}"`;
  let m = read(MANIFEST_FILE);
  if (m.includes(vnOff)) { m = m.replace(vnOff, vnOn); write(MANIFEST_FILE, m); nameFlipped = true; }
  else if (!m.includes(vnOn)) { console.error('✗ 找不到 AndroidManifest.xml 里的 versionName（' + vnOff + '）'); process.exit(1); }
  console.log('· 构建期已把版本名设为「' + DISPLAY + '」');
}

write('changelog.txt', changelogText);
console.log(`✓ changelog.txt 已同步（${Math.min(KEEP_VERSIONS, blocks.length)} 个版本）`);

// 构建要 Android 工具链：本机固定位置兜底（也认环境变量）
const TOOLCHAIN = 'D:/Program Files/WorkBuddyCache/apk_work';
const env = { ...process.env };
if (!env.ANDROID_BUILD_TOOLS) env.ANDROID_BUILD_TOOLS = `${TOOLCHAIN}/build-tools/android-14`;
if (!env.ANDROID_JAR) env.ANDROID_JAR = `${TOOLCHAIN}/sdk/platforms/android-34/android.jar`;
if (!env.JAVA_HOME) env.JAVA_HOME = `${TOOLCHAIN}/jdk/jdk-17.0.20.1+1`;
env.PATH = `${env.JAVA_HOME}/bin:${env.PATH}`;
for (const k of ['ANDROID_BUILD_TOOLS', 'ANDROID_JAR', 'JAVA_HOME']) {
  if (!fs.existsSync(env[k])) { console.error(`✗ 找不到 ${k}：${env[k]}`); process.exit(1); }
}

// ---------- 包内资料：设置页「当前版本」的说明浮窗离线也能看到本版更新 ----------
{
  const assets = path.join(HERE, 'assets');
  fs.mkdirSync(assets, { recursive: true });
  fs.writeFileSync(path.join(assets, 'build_info.txt'),
    `${VER}\n${CODE}\n${STAMP}\n${TEST ? '测试通道' : '正式版'}\n`, 'utf8');
  fs.copyFileSync(path.join(HERE, 'changelog.txt'), path.join(assets, 'changelog.txt'));
  console.log(`· 包内资料已写入 assets（build_info + changelog，${STAMP}）`);
}

try {
  execFileSync('node', ['build.mjs'], { cwd: HERE, stdio: 'inherit', env });
} finally {
  if (flipped) { // 还原 testBuild 默认值，避免污染下一次正式构建
    let s = read(SETTINGS_FILE); s = s.replace(TEST_ON, TEST_OFF); write(SETTINGS_FILE, s); flipped = false;
    console.log('· 已还原 testBuild 默认为 false');
  }
  if (nameFlipped) { // 还原版本名（去掉 build 号与「测试版」字样，避免污染下一次构建）
    let m = read(MANIFEST_FILE);
    m = m.replace(`android:versionName="${DISPLAY}"`, `android:versionName="${VER}"`);
    write(MANIFEST_FILE, m); nameFlipped = false;
    console.log('· 已还原版本名为 ' + VER);
  }
}

// 构建产物的文件名来自清单里的 versionName（构建期已注入 DISPLAY，带 build 号）
const apk = path.join(HERE, 'out', `3D车况 v${DISPLAY}.apk`);
if (!fs.existsSync(apk)) { console.error(`✗ 没找到构建产物：${apk}`); process.exit(1); }
const APK_BYTES = fs.statSync(apk).size; // 版本文件第 4 行：更新包大小（字节），App 更新弹窗显示

fs.mkdirSync(DEPLOY_DIR, { recursive: true });
// 命名包直接沿用带 build 号的显示名，跟产物文件名一致
const namedApk = `3D车况 v${DISPLAY}.apk`;
fs.copyFileSync(apk, path.join(DEPLOY_DIR, namedApk));

if (TEST) {
  // 测试通道：双写「根目录 + test/ 子目录」
  //   - 根目录 version_test.txt / latest_test.apk：给 App 内 Updater 读（它读的是站点根）
  //   - test/ 子目录：给下载页 index.html 的测试版卡片读（设计上测试版隔离在 test/）
  //   version_test.txt 第一行带 build 号与「测试版」字样，下载页版本号直接显示带 build 号的测试版版本名
  const TEST_DIR = path.join(DEPLOY_DIR, 'test');
  fs.mkdirSync(TEST_DIR, { recursive: true });
  for (const d of [DEPLOY_DIR, TEST_DIR]) {
    fs.copyFileSync(apk, path.join(d, 'latest_test.apk'));
    fs.writeFileSync(path.join(d, 'version_test.txt'), `${DISPLAY}\n${CODE}\n${STAMP}\n${APK_BYTES}\n`, 'utf8');
    fs.copyFileSync(path.join(HERE, 'changelog.txt'), path.join(d, 'changelog_test.txt'));
  }
  fs.copyFileSync(apk, path.join(TEST_DIR, namedApk));
  // 清掉根目录里上次误留的测试命名包（测试版命名包只该在 test/）
  for (const f of fs.readdirSync(DEPLOY_DIR)) {
    if (/^3D车况 v.*测试版.*\.apk$/.test(f)) fs.unlinkSync(path.join(DEPLOY_DIR, f));
  }
  console.log('\n✓ 测试通道暂存完成（根目录 + test/ 双写）：');
  console.log('   version_test.txt = ' + DISPLAY + ' / ' + CODE + ' / ' + STAMP);
  console.log('   latest_test.apk、changelog_test.txt 已更新（两处）');
  console.log('   ' + namedApk + ' 已放入 test/');
  console.log('   （正式通道 version.txt / latest.apk / changelog.txt 未改动）');
} else {
  fs.copyFileSync(apk, path.join(DEPLOY_DIR, 'latest.apk'));
  fs.writeFileSync(path.join(DEPLOY_DIR, 'version.txt'), `${DISPLAY}\n${CODE}\n${STAMP}\n${APK_BYTES}\n`, 'utf8');
  fs.copyFileSync(path.join(HERE, 'changelog.txt'), path.join(DEPLOY_DIR, 'changelog.txt'));
  // ★正式发版只动正式通道：测试通道（version_test.txt / latest_test.apk / changelog_test.txt）保持
  //   上一轮测试版不动。装测试版的车机把「测试版更新」关掉就走正式通道，正常收到正式版更新。
  // 清掉旧版本包，只留这次的（latest.apk 除外）；命名包已带 build 号
  for (const f of fs.readdirSync(DEPLOY_DIR)) {
    if (/^3D车况 v.*\.apk$/.test(f) && f !== namedApk) fs.unlinkSync(path.join(DEPLOY_DIR, f));
  }
  console.log('\n✓ 正式通道暂存完成：');
  console.log('   version.txt = ' + DISPLAY + ' / ' + CODE + ' / ' + STAMP);
  console.log('   latest.apk、changelog.txt 已更新');
}
console.log('部署目录内容：');
for (const f of fs.readdirSync(DEPLOY_DIR).sort()) console.log('   ' + f);
console.log(`\n下一步：部署到线上（站点部署工具），完成后线上 ${TEST ? 'version_test.txt' : 'version.txt'} 首行应为 ` + DISPLAY);
