#!/usr/bin/env bash
# DSH Android 发版流水线：版本迭代 -> 打包运行时 -> 编译 APK -> 提交 -> 打 tag
#                      -> 推送 main/tag -> 建 GitHub Release 并上传 APK
#
# 用法：
#   tools/release.sh                          # 默认：-android.N 自增一位，versionCode+1
#   tools/release.sh --bump none              # 不改版本，重发当前版本
#   tools/release.sh --version 0.2.0-rc.2-android.3
#   tools/release.sh --skip-package           # 跳过 package-runtime（运行时未变时省时间）
#   tools/release.sh --no-push                # 只本地提交 + 构建，不推送、不发 Release
#   tools/release.sh --notes-file notes.md    # 自定义 Release 说明
#
# 认证：git push 与 gh 都用 ~/.gh_token（或已导出的 GH_TOKEN），不写入仓库。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

GRADLE_FILE="app-shell/app/build.gradle"
APK_OUT="app-shell/app/build/outputs/apk/debug/app-debug.apk"
META_OUT="app-shell/app/build/outputs/apk/debug/output-metadata.json"
DIST_DIR="dist"
REPO="johnson020202/deepseek-harness-android"
JAVA_HOME_DEFAULT="/opt/homebrew/opt/openjdk@21"

BUMP="android"
NEW_VERSION=""
NOTES_FILE=""
SKIP_PACKAGE=0
NO_PUSH=0

while [ $# -gt 0 ]; do
  case "$1" in
    --bump) BUMP="$2"; shift 2 ;;
    --bump=*) BUMP="${1#*=}"; shift ;;
    --version) NEW_VERSION="$2"; shift 2 ;;
    --version=*) NEW_VERSION="${1#*=}"; shift ;;
    --notes-file) NOTES_FILE="$2"; shift 2 ;;
    --notes-file=*) NOTES_FILE="${1#*=}"; shift ;;
    --skip-package) SKIP_PACKAGE=1; shift ;;
    --no-push) NO_PUSH=1; shift ;;
    -h|--help) sed -n '2,18p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

GH_TOKEN="${GH_TOKEN:-$(cat "$HOME/.gh_token" 2>/dev/null || true)}"
if [ -z "$GH_TOKEN" ]; then
  echo "缺少 GH_TOKEN（~/.gh_token 不存在）" >&2
  exit 1
fi
export GH_TOKEN

cur_code="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]+([0-9]+).*/\1/p' "$GRADLE_FILE")"
cur_name="$(sed -nE "s/^[[:space:]]*versionName[[:space:]]+'([^']+)'.*/\1/p" "$GRADLE_FILE")"
[ -n "$cur_code" ] && [ -n "$cur_name" ] || { echo "无法解析 $GRADLE_FILE 里的版本" >&2; exit 1; }

# ---- 版本计算 ---------------------------------------------------------------
if [ -n "$NEW_VERSION" ]; then
  next_name="$NEW_VERSION"
  next_code=$((cur_code + 1))
elif [ "$BUMP" = "none" ]; then
  next_name="$cur_name"
  next_code="$cur_code"
else
  case "$BUMP" in
    android)
      if [[ "$cur_name" =~ ^(.*-android\.)([0-9]+)$ ]]; then
        next_name="${BASH_REMATCH[1]}$((BASH_REMATCH[2] + 1))"
      else
        next_name="${cur_name}.android.1"
      fi
      ;;
    major|minor|patch)
      base="${cur_name%%-android.*}"
      IFS=. read -r mj mn pt <<<"$base"
      case "$BUMP" in
        major) mj=$((mj + 1)); mn=0; pt=0 ;;
        minor) mn=$((mn + 1)); pt=0 ;;
        patch) pt=$((pt + 1)) ;;
      esac
      next_name="${mj}.${mn}.${pt}-android.1"
      ;;
    *) echo "--bump 只支持 android|major|minor|patch|none" >&2; exit 2 ;;
  esac
  next_code=$((cur_code + 1))
fi

if [ "$next_name" != "$cur_name" ] || [ "$next_code" != "$cur_code" ]; then
  perl -pi -e "s/^(\s*versionCode\s+)$cur_code\$/\${1}$next_code/" "$GRADLE_FILE"
  perl -pi -e "s/^(\s*versionName\s+)'$cur_name'/\${1}'$next_name'/" "$GRADLE_FILE"
fi
version="$next_name"
tag="v$version"
echo "==> 版本: $cur_name ($cur_code) -> $version ($next_code)"

# ---- 运行时打包 -------------------------------------------------------------
if [ "$SKIP_PACKAGE" = "0" ]; then
  echo "==> 打包运行时 node tools/package-runtime.mjs"
  node tools/package-runtime.mjs
else
  echo "==> 跳过运行时打包（--skip-package）"
fi

if [ ! -f "app-shell/app/src/main/assets/runtime/runtime-payload.bin" ]; then
  echo "缺少 assets/runtime/runtime-payload.bin，先跑 tools/package-runtime.mjs" >&2
  exit 1
fi

# ---- 编译 -------------------------------------------------------------------
# 总是 clean：AGP 增量打包遇到大文件增删会留下 40MB 级空洞（逻辑体积翻倍），
# clean 后按顺序重写 zip 才能保证 APK 体积真实。
echo "==> 编译 debug APK（clean build）"
( cd app-shell && JAVA_HOME="${JAVA_HOME:-$JAVA_HOME_DEFAULT}" ./gradlew :app:clean :app:assembleDebug --console=plain )

[ -f "$APK_OUT" ] || { echo "未找到 $APK_OUT" >&2; exit 1; }
built_name="$(python3 -c "import json;print(json.load(open('$META_OUT'))['elements'][0]['versionName'])" 2>/dev/null || true)"
built_code="$(python3 -c "import json;print(json.load(open('$META_OUT'))['elements'][0]['versionCode'])" 2>/dev/null || true)"
if [ -n "$built_name" ] && [ "$built_name" != "${version}-debug" ]; then
  echo "APK 版本不匹配: 期望 ${version}-debug，实际 $built_name" >&2
  exit 1
fi
if [ -n "$built_code" ] && [ "$built_code" != "$next_code" ]; then
  echo "APK versionCode 不匹配: 期望 $next_code，实际 $built_code" >&2
  exit 1
fi
echo "==> APK 版本: ${built_name:-?} (versionCode ${built_code:-?})"

mkdir -p "$DIST_DIR"
asset="$DIST_DIR/dsh-android-${version}.apk"
cp -f "$APK_OUT" "$asset"
sha="$(shasum -a 256 "$asset" | awk '{print $1}')"
printf '%s  %s\n' "$sha" "$(basename "$asset")" > "$asset.sha256"
size="$(stat -f%z "$asset")"
size_mib="$(python3 -c "print(f'{$size/1048576:.1f}')")"
echo "==> 资产: $asset ($size bytes, $size_mib MiB) sha256=$sha"

# README 同步版本号与体积
perl -pi -e "s/versionName \`[^\`]+\`/versionName \`${version}-debug\`/" README.md
perl -pi -e "s/当前 debug APK 为 [0-9,]+ bytes（[0-9.]+ MiB；/当前 debug APK 为 $(python3 -c "print(f'{$size:,}')") bytes（${size_mib} MiB；/" README.md

# ---- 提交 -------------------------------------------------------------------
git add README.md "$GRADLE_FILE" .gitignore tools/release.sh
if ! git diff --cached --quiet; then
  git commit -m "release: ${version}" -m "versionCode ${next_code}; APK ${size} bytes, sha256 ${sha}"
  echo "==> 已提交 $(git rev-parse --short HEAD)"
else
  echo "==> 没有需要提交的改动"
fi

if git rev-parse "$tag" >/dev/null 2>&1; then
  echo "tag $tag 已存在，跳过创建" >&2
else
  git tag -a "$tag" -m "DSH Android ${version}"
fi

# ---- 推送 + Release ---------------------------------------------------------
if [ "$NO_PUSH" = "1" ]; then
  echo "==> --no-push：跳过推送与 Release"
  echo "    手动推送: git push origin main && git push origin $tag"
  exit 0
fi

CRED=(-c credential.helper= -c "credential.helper=!f() { echo username=johnson020202; echo \"password=\$GH_TOKEN\"; }; f")

echo "==> 同步远端 main"
git "${CRED[@]}" fetch origin main
if ! git merge-base --is-ancestor origin/main HEAD; then
  echo "==> 本地落后远端，先 rebase"
  git rebase origin/main || { echo "rebase 有冲突，解决后重新执行本脚本" >&2; exit 1; }
fi
if git ls-remote --exit-code --tags origin "refs/tags/$tag" >/dev/null 2>&1; then
  echo "远端已存在 tag $tag，版本号必须递增后再发版" >&2
  exit 1
fi

echo "==> 推送 main 与 $tag"
git "${CRED[@]}" push origin main
git "${CRED[@]}" push origin "$tag"

notes_tmp="$(mktemp -t dsh-notes)"
if [ -n "$NOTES_FILE" ]; then
  cp "$NOTES_FILE" "$notes_tmp"
else
  prev_tag="$(git describe --tags --abbrev=0 "$tag^" 2>/dev/null || true)"
  {
    echo "# DSH Android ${version}（debug）"
    echo
    echo "包名 \`com.deepseek.dsh.android.debug\`，与旧 \`com.deepseek.harness\` 独立共存。"
    echo
    echo "## 资产"
    echo
    echo "- **APK ${size} bytes（约 ${size_mib} MiB）**，单文件直接安装"
    echo "- SHA256：\`${sha}\`（见 \`$(basename "$asset").sha256\`）"
    echo
    echo '```bash'
    echo "adb install -r -t $(basename "$asset")"
    echo '```'
    echo
    if [ -n "$prev_tag" ]; then
      echo "## 自 ${prev_tag} 起的改动"
      echo
      git log --no-merges --pretty='- %s' "${prev_tag}..${tag}"
      echo
    fi
    echo "## 远程下载"
    echo
    echo '```bash'
    echo "gh release download ${tag} -R ${REPO} -p '*.apk'"
    echo '```'
    echo
    echo "APK 可直接从公开 Release 页面下载，无需 GitHub 账号。"
  } > "$notes_tmp"
fi

if gh release view "$tag" -R "$REPO" >/dev/null 2>&1; then
  echo "==> Release $tag 已存在，覆盖资产"
else
  # 先只建 Release（不带宽资产），APK 单独上传并重试；大文件一次上传失败不至于把整条流水线打回。
  gh release create "$tag" -R "$REPO" \
    --title "DSH Android ${version} (debug)" --notes-file "$notes_tmp"
fi

upload_ok=0
for attempt in 1 2 3; do
  echo "==> 上传资产（第 $attempt 次）"
  if gh release upload "$tag" "$asset" "$asset.sha256" -R "$REPO" --clobber; then
    upload_ok=1
    break
  fi
  echo "上传失败（第 $attempt 次），30s 后重试" >&2
  sleep 30
done
if [ "$upload_ok" != "1" ]; then
  echo "APK 上传连续失败。Release 已建、tag 已推；修复网络后执行：" >&2
  echo "  gh release upload $tag $asset $asset.sha256 -R $REPO --clobber" >&2
  rm -f "$notes_tmp"
  exit 1
fi
short="$(git rev-parse --short=7 HEAD)"
mirror="$DIST_DIR/dsh-android-quiet-${next_code}-${short}.apk"
cp "$asset" "$mirror"
printf '%s  %s\n' "$sha" "$(basename "$mirror")" > "$mirror.sha256"
gh release create "quiet-workspace-${short}" "$mirror" "$mirror.sha256" -R "$REPO" \
  --target "$(git rev-parse HEAD)" --prerelease --latest=false \
  --title "DSH Android ${version}（应用内更新）" --notes-file "$notes_tmp"
rm -f "$notes_tmp"

echo
echo "==> 完成"
echo "    下载页: https://github.com/${REPO}/releases/tag/${tag}"
echo "    远程取包: gh release download ${tag} -R ${REPO} -p '*.apk'"
gh release view "$tag" -R "$REPO" --json assets --jq '.assets[] | "    " + .name + "  " + (.size|tostring) + " bytes"'
