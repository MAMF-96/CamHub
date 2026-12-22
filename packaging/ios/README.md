# CamHub on iOS

CI (`.github/workflows/build.yml`) only links the iOS simulator framework; it does not produce an app or `.ipa`.
Build the app on a Mac with Xcode, or make an unsigned `.ipa` there and sideload it.

The Xcode project is generated from `iosApp/project.yml` with [XcodeGen](https://github.com/yonaskolb/XcodeGen):

```sh
brew install xcodegen
cd iosApp && xcodegen          # creates iosApp.xcodeproj
```

The pre-build script runs `./gradlew :composeApp:embedAndSignAppleFrameworkForXcode`, so the Kotlin
`ComposeApp` framework is built automatically.

## Making an unsigned .ipa

```sh
cd iosApp
xcodebuild -project iosApp.xcodeproj -scheme iosApp -configuration Release -sdk iphoneos \
  -derivedDataPath build CODE_SIGNING_ALLOWED=NO
mkdir -p Payload && cp -r build/Build/Products/Release-iphoneos/*.app Payload/
zip -r CamHub-ios-unsigned.ipa Payload
```

## Installing the unsigned .ipa with xtool (Linux/Windows/macOS)

[xtool](https://github.com/xtool-org/xtool) signs and installs IPAs with a free Apple ID, no Xcode needed.

1. Install xtool (see its README) and run `xtool setup` once (signs in with your Apple ID, creates a dev certificate).
2. Plug in the iPhone (trusted, Developer Mode enabled: Settings > Privacy & Security > Developer Mode).
3. `xtool devices` to confirm the device is seen, then:
   ```sh
   xtool install CamHub-ios-unsigned.ipa
   ```
   xtool re-signs the app with your certificate and provisioning profile and installs it.
4. On the phone: Settings > General > VPN & Device Management > trust your Apple ID.

A free Apple ID certificate expires after **7 days**; re-run `xtool install` to refresh. Free accounts are also
limited to 3 sideloaded apps and cannot use some entitlements.
