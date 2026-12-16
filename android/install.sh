#!/usr/bin/env bash
set -euo pipefail

repo='vryahn/nutri'
package='app.nutrimetry.android'
certificate='2f6d1936cd38f9adc7633b7601d6b35becb6a34edf1f72b86422a4da69065fd0'
run_id=''
serial=''
check=false

usage() {
    echo 'Usage: bash android/install.sh [--run-id ID] [--serial SERIAL] [--check]'
}

fail() {
    echo "$*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --run-id)
            [[ ${2:-} =~ ^[0-9]+$ ]] || fail '--run-id requires a numeric GitHub Actions run ID.'
            run_id="$2"
            shift 2
            ;;
        --serial)
            [[ -n ${2:-} && $2 != -* ]] || fail '--serial requires an adb device serial.'
            serial="$2"
            shift 2
            ;;
        --check)
            check=true
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            usage >&2
            fail 'Unrecognized option.'
            ;;
    esac
done

command -v gh >/dev/null || fail 'GitHub CLI (gh) is required.'
if [[ -z $run_id ]]; then
    run_id="$(gh run list --repo "$repo" --workflow android.yml --branch main --status success \
        --limit 1 --json databaseId --jq '.[0].databaseId // empty')"
fi
[[ $run_id =~ ^[0-9]+$ ]] || fail 'No successful Android run found on main.'
run_summary="$(gh run view "$run_id" --repo "$repo" --json workflowName,headBranch,status,conclusion \
    --jq '[.workflowName, .headBranch, .status, .conclusion] | join(" ")')"
[[ $run_summary == 'Android main completed success' ]] || fail 'Run must be a successful Android workflow on main.'

download="$(mktemp -d)"
trap 'rm -rf "$download"' EXIT
gh run download "$run_id" --repo "$repo" --name nutri-android --dir "$download"
apk="$download/Nutri.apk"
[[ -f $apk && -f $apk.sha256 ]] || fail 'Artifact is missing Nutri.apk or its SHA-256 file.'
computed="$(shasum -a 256 "$apk")"
expected="$(cat "$apk.sha256")"
[[ "$expected" == "${computed%% *}  Nutri.apk" ]] || fail 'APK SHA-256 mismatch.'

apksigner="$(command -v apksigner || true)"
if [[ -z $apksigner ]]; then
    sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
    for candidate in "$sdk_root"/build-tools/*/apksigner; do
        if [[ -x $candidate ]]; then
            apksigner="$candidate"
        fi
    done
fi
if [[ -n $apksigner ]]; then
    signed="$("$apksigner" verify --print-certs "$apk")"
    digest="$(awk -F ': ' '/^Signer #1 certificate SHA-256 digest:/ {print $2}' <<< "$signed")"
    [[ "$digest" == "$certificate" ]] || fail 'APK signing certificate mismatch.'
    echo "Verified SHA-256 and signing certificate for Android run $run_id."
else
    echo "Verified SHA-256 for Android run $run_id. apksigner unavailable for certificate verification." >&2
fi
if $check; then
    exit 0
fi

command -v adb >/dev/null || fail 'Android platform-tools (adb) is required for installation.'
attached="$(adb devices)"
phone=''
count=0
while read -r candidate state _; do
    [[ $state == device && $candidate != emulator-* ]] || continue
    [[ -z $serial || "$candidate" == "$serial" ]] || continue
    kernel_qemu="$(adb -s "$candidate" shell getprop ro.kernel.qemu | tr -d '\r')"
    boot_qemu="$(adb -s "$candidate" shell getprop ro.boot.qemu | tr -d '\r')"
    [[ $kernel_qemu != 1 && $boot_qemu != 1 ]] || continue
    phone="$candidate"
    count=$((count + 1))
done <<< "$attached"

[[ $count -gt 0 ]] || fail 'No authorized physical Android device matched. Connect the phone and accept its USB debugging prompt.'
[[ $count -eq 1 ]] || fail 'Multiple authorized Android devices matched. Select the target with --serial.'
api="$(adb -s "$phone" shell getprop ro.build.version.sdk | tr -d '\r')"
[[ $api =~ ^[0-9]+$ && $api -ge 26 ]] || fail 'Nutri requires Android API 26 or newer.'

adb -s "$phone" install -r "$apk"
launch="$(adb -s "$phone" shell am start -W -n "$package/.MainActivity")"
grep -Eq '^Status: ok[[:space:]]*$' <<< "$launch" || fail 'Nutri installed but its activity did not launch.'
process="$(adb -s "$phone" shell pidof "$package" | tr -d '\r')"
[[ -n $process ]] || fail 'Nutri launched but its process is no longer active.'
echo 'Nutri installed and started on the selected phone.'
