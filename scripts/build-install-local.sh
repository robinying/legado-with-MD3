#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KEY_DIR="${LEGADO_KEY_DIR:-/Users/robinying/mycode/key}"
MODE="noR8"          # noR8 | release | debug
FLAVOR="core"        # core | comic
APP_ID_SUFFIX=".debug"
INSTALL_APK=true
RUN_LINT=false
DEVICE_SERIAL=""
WORKERS="${LEGADO_GRADLE_WORKERS:-8}"
R8_WORKERS="${LEGADO_R8_WORKERS:-4}"

usage() {
  cat <<'EOF'
一键本地快速打包并安装脚本 (Legado MD3)

用法:
  ./scripts/build-install-local.sh [选项]

选项:
  --noR8                 打 noR8 变体（默认，跳过 R8 混淆，速度最快）
  --release              打完整 release 变体（开启 R8，默认跳过 lintVital 并开启多线程）
  --debug                打 debug 变体
  --core                 基础版 core（默认）
  --comic                漫画增强版 comic
  --suffix <suffix>      release/noR8 的包名后缀，默认 .debug；传 none 则不加后缀
  --with-lint            保留 lintVital 检查（默认跳过以提速）
  --no-install           只打包，不执行 adb install
  --device <serial>      指定 adb 设备序列号
  --key-dir <dir>        签名目录（含 Key.jks 与 password.txt），默认 /Users/robinying/mycode/key
  --setup-gradle-props   将本机高配 Gradle/Kotlin/R8 内存与并发参数写入 ~/.gradle/gradle.properties
  -h, --help             显示帮助

示例:
  ./scripts/build-install-local.sh                    # 默认：极速 core noR8 (.debug 后缀) + 签名 + 安装
  ./scripts/build-install-local.sh --release          # 完整 core release (.debug 后缀) + 签名 + 安装
  ./scripts/build-install-local.sh --release --comic  # 漫画增强版 release + 签名 + 安装
  ./scripts/build-install-local.sh --setup-gradle-props
EOF
}

setup_gradle_props() {
  local props_file="${HOME}/.gradle/gradle.properties"
  mkdir -p "${HOME}/.gradle"
  touch "${props_file}"

  if grep -q "# legado-local-fast-build" "${props_file}"; then
    echo "已存在 legado-local-fast-build 配置，跳过写入：${props_file}"
    return 0
  fi

  cat >> "${props_file}" <<'EOF'

# legado-local-fast-build
org.gradle.jvmargs=-Xmx8g -Xms1g -XX:MaxMetaspaceSize=1536m -XX:+UseG1GC
org.gradle.workers.max=8
kotlin.daemon.jvmargs=-Xmx6g -Xms512m -XX:MaxMetaspaceSize=768m -XX:+UseG1GC
android.r8.maxWorkers=4
EOF
  echo "已写入本机加速配置到：${props_file}"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --noR8) MODE="noR8"; shift ;;
    --release) MODE="release"; shift ;;
    --debug) MODE="debug"; shift ;;
    --core) FLAVOR="core"; shift ;;
    --comic) FLAVOR="comic"; shift ;;
    --suffix) APP_ID_SUFFIX="$2"; shift 2 ;;
    --with-lint) RUN_LINT=true; shift ;;
    --no-install) INSTALL_APK=false; shift ;;
    --device) DEVICE_SERIAL="$2"; shift 2 ;;
    --key-dir) KEY_DIR="$2"; shift 2 ;;
    --setup-gradle-props) setup_gradle_props; exit 0 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage; exit 1 ;;
  esac
done

FLAVOR_CAP="$(tr '[:lower:]' '[:upper:]' <<< "${FLAVOR:0:1}")${FLAVOR:1}"
case "${MODE}" in
  noR8)    BUILD_TYPE_CAP="NoR8";    APK_SUBDIR="noR8" ;;
  release) BUILD_TYPE_CAP="Release"; APK_SUBDIR="release" ;;
  debug)   BUILD_TYPE_CAP="Debug";   APK_SUBDIR="debug" ;;
  *) echo "不支持的模式: ${MODE}" >&2; exit 1 ;;
esac

TASK=":app:assembleApp${FLAVOR_CAP}${BUILD_TYPE_CAP}"

# 从环境变量或 KEY_DIR/password.txt 读取签名凭据（脚本本身不保存密码）
STORE_FILE="${RELEASE_STORE_FILE:-}"
STORE_PASS="${RELEASE_STORE_PASSWORD:-}"
KEY_ALIAS="${RELEASE_KEY_ALIAS:-}"
KEY_PASS="${RELEASE_KEY_PASSWORD:-}"

if [[ -z "${STORE_FILE}" && -f "${KEY_DIR}/password.txt" ]]; then
  mapfile_compat=()
  while IFS= read -r line || [[ -n "${line}" ]]; do
    line="${line%$'\r'}"
    mapfile_compat+=("${line}")
  done < "${KEY_DIR}/password.txt"

  if [[ ${#mapfile_compat[@]} -ge 4 ]]; then
    STORE_FILE="${KEY_DIR}/${mapfile_compat[0]}"
    STORE_PASS="${mapfile_compat[1]}"
    KEY_ALIAS="${mapfile_compat[2]#Alias:}"
    KEY_PASS="${mapfile_compat[3]}"
  fi
fi

GRADLE_ARGS=(
  "${TASK}"
  "-PenableAbiSplits=false"
  "-Dorg.gradle.workers.max=${WORKERS}"
  "-Pandroid.r8.maxWorkers=${R8_WORKERS}"
)

if [[ "${MODE}" != "debug" && "${APP_ID_SUFFIX}" != "none" && -n "${APP_ID_SUFFIX}" ]]; then
  GRADLE_ARGS+=("-PreleaseAppIdSuffix=${APP_ID_SUFFIX}")
fi

if [[ -n "${STORE_FILE}" && -f "${STORE_FILE}" ]]; then
  GRADLE_ARGS+=(
    "-PRELEASE_STORE_FILE=${STORE_FILE}"
    "-PRELEASE_STORE_PASSWORD=${STORE_PASS}"
    "-PRELEASE_KEY_ALIAS=${KEY_ALIAS}"
    "-PRELEASE_KEY_PASSWORD=${KEY_PASS}"
  )
else
  echo "警告：未找到签名文件（${STORE_FILE:-未配置}），将按默认配置打包。" >&2
fi

if [[ "${RUN_LINT}" == "false" && "${MODE}" != "debug" ]]; then
  GRADLE_ARGS+=(
    "-x" "lintVitalApp${FLAVOR_CAP}${BUILD_TYPE_CAP}"
    "-x" "lintVitalAnalyzeApp${FLAVOR_CAP}${BUILD_TYPE_CAP}"
  )
fi

echo "==> 开始构建: ${TASK} (suffix=${APP_ID_SUFFIX}, workers=${WORKERS}, r8Workers=${R8_WORKERS}, lint=${RUN_LINT})"
START_TS=$(date +%s)
(
  cd "${ROOT_DIR}"
  ./gradlew "${GRADLE_ARGS[@]}"
)
END_TS=$(date +%s)
echo "==> 构建完成，耗时 $((END_TS - START_TS)) 秒"

APK_DIR="${ROOT_DIR}/app/build/outputs/apk/app${FLAVOR_CAP}/${APK_SUBDIR}"
APK_PATH="$(find "${APK_DIR}" -maxdepth 1 -name "*.apk" -print | head -n 1)"
if [[ -z "${APK_PATH}" || ! -f "${APK_PATH}" ]]; then
  echo "未在 ${APK_DIR} 找到生成的 APK" >&2
  exit 1
fi
echo "==> APK 路径: ${APK_PATH}"

if [[ "${INSTALL_APK}" == "true" ]]; then
  ADB_CMD=(adb)
  if [[ -n "${DEVICE_SERIAL}" ]]; then
    ADB_CMD+=(-s "${DEVICE_SERIAL}")
  fi
  echo "==> 安装到手机..."
  "${ADB_CMD[@]}" install -r --no-incremental "${APK_PATH}"
  echo "==> 安装完成！"
fi
