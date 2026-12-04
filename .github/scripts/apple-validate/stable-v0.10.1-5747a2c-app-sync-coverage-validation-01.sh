#!/usr/bin/env bash
set -euo pipefail

output="${APPLE_VALIDATE_OUTPUT:-$PWD/.tmp/qa/apple-validate/results}"
derived_data="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/yamibo-appsync.XXXXXXXX")"
mkdir -p "$output"

udid="$(xcrun simctl list devices available -j | python3 -c '
import json, sys
runtimes = json.load(sys.stdin)["devices"]
for runtime, devices in reversed(list(runtimes.items())):
    if ".iOS-" in runtime:
        for device in devices:
            if device.get("isAvailable") and device["name"].startswith("iPhone"):
                print(device["udid"])
                sys.exit(0)
sys.exit("No available iPhone simulator")
')"

xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
    -destination "id=$udid" -derivedDataPath "$derived_data" \
    -resultBundlePath "$output/build.xcresult" \
    CODE_SIGNING_ALLOWED=NO ENABLE_USER_SCRIPT_SANDBOXING=NO build

app="$derived_data/Build/Products/Debug-iphonesimulator/yamibo_app.app"
[[ -d "$app" ]]
bundle_id="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app/Info.plist")"
xcrun simctl boot "$udid"
trap 'xcrun simctl shutdown "$udid" || true' EXIT
xcrun simctl bootstatus "$udid" -b
./gradlew :shared:iosSimulatorArm64Test --console=plain --max-workers=2
cp -R shared/build/test-results/iosSimulatorArm64Test "$output/native-tests"

xcrun simctl install "$udid" "$app"
xcrun simctl launch "$udid" "$bundle_id"
xcrun simctl io "$udid" screenshot "$output/yamibo-launch.png"
