# NatsuyumeEngine-Kotlin — Agent & Contributor Rules

1. **Legacy Reference Only:** Never modify files in `../core/`, `../android/`, or `../build-desktop/`. Treat them strictly as historical reference.
2. **Kotlin Owns Business Logic:** Keep engine state, queue logic, and orchestration in Kotlin (`commonMain`). Keep `native/` focused on the thin JNI-to-`libmpv` boundary.
3. **Minimal Dependencies:** Do not add SQLite, TagLib, or unrelated libraries without explicit milestone authorization.
4. **No Placeholder Pretense:** Do not add stubbed playback or queue implementations that pretend to work.
5. **Verify Before Claiming:** Always run `./gradlew check` (or `gradle check`) and `cmake` after changes, and report exact observed results. Changes touching `native/`, JNI, `MpvHandleGate`, `MpvEventReader`, `MpvPlaybackEventInterpreter`, or native integration behavior must also run `./gradlew nativeIntegrationTest`.
6. **Keep Changes Small:** Make focused, reviewable changes and document compatibility assumptions.
