# AI phone testers

[mobile-agent-testers](https://github.com/pierridotite/mobile-agent-testers) runs Claude agents that use Cam Hub on
Android emulators and iOS Simulators, on GitHub Actions. It lives in its own repo and needs your Claude sign-in, so
the owner sets it up once, in their own terminal (its "Quick start"). Never paste the token anywhere else.

Copy `docs/mobile-testers-brief.md` to the testers repo as `briefs/camhub.md`, then:

```bash
gh workflow run agent-testers.yml -f source_repo=MAMF-96/CamHub -f app_dir=. -f app_id=com.camhub.app \
  -f framework=kmp -f brief=briefs/camhub.md -f android_personas=anna,malik -f ios_personas=none
bash scripts/collect.sh <run id>
```

- A private app repo also needs a read-only access for that repo (see the "Private repo" line of its README).
- Runners are free only for public repos; on a private one, macOS minutes count ten times. Start with Android.
- The runners have no real camera: this finds UI, layout, Arabic/RTL and error-handling bugs, not stream bugs.
  Streams are covered by `CameraSimLiveTest` and by testing on your own cameras.
