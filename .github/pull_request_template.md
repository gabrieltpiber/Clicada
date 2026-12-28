## Summary

- What changed and why?
- Link any related issue: `Closes #...`

## Verification

Describe what you ran and what you observed (note physical device model and `Thermal Status` when applicable):

- [ ] `cd engine && cargo test && cargo fmt --check && cargo clippy --all-targets -- -D warnings`
- [ ] `./gradlew testDebugUnitTest testReleaseUnitTest lintDebug lintRelease`
- [ ] `./gradlew compileDebugAndroidTestKotlin assembleDebug assembleRelease`
- [ ] Tested on physical device (`adb install -r` + `am instrument`) — *never `connectedDebugAndroidTest` on a personal phone*

## Checklist

- [ ] Keeps offline/no-backup privacy guarantees intact (`ManifestPrivacyTest`)
- [ ] Preserves JNI/persistence enum order and `app/proguard-rules.pro` rules (if applicable)
- [ ] Screenshots attached for UI changes (portrait, landscape, or large font scale as relevant)
