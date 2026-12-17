# Widget test plan

Phase 0 changes Markdown only. Use `./tools/check.sh --repo`, verify links and
check that the branch diff contains only the five requested documents.
The cases below are implementation acceptance tests.

| Layer | Scenarios and expected results |
| --- | --- |
| JVM | Use the existing fixtures and extend `app/src/test/java/app/conduit/android/launch/LaunchLogicTest.kt`. Test malformed and duplicate parameters, missing or wrong scope, stale generation, missing bot, removed instance and repeated delivery. Invalid actions never resolve or mutate. |
| State and projection | Use a fake clock and two scopes with identical profile names. Check independent preferences, safe cold defaults, stale and empty data, sign-out, profile switch, deletion, restore remapping and late results. Old data cannot repopulate a cleared widget. |
| Robolectric | Test configuration cancellation and successful return of the correct ID, provider updates/options/deletion, intent identity for two instances and a changed slot, and fallback after state loss. Check that launcher payloads omit credentials, server URLs and private fields in redacted mode. |
| Host | Use API 26, API 31 and API 36 where available. Cover a reference launcher and an OEM launcher, resize in both axes, app upgrade with existing placement, process death, reboot, offline operation and warm/cold taps. Test smaller grids, landscape, RTL, large font and TalkBack. |
| Security and voice | Exercise locked/signed-out state, canceled unlock, cross-account intents, revoked access, stale taps and denied microphone permission. Verify launcher data clears on invalidation and recording only begins in the foreground after permission. |
| Cost | Compare the existing provider with 1 and 5 configured widgets using identical cached data. Record cold update time, process memory, update counts and serialized payload size. Verify zero widget-triggered network requests or scheduled jobs and no redraw for unchanged inputs. |

Run `./tools/check.sh --repo --android` on implementation increments and
record device results in the pull request. Exercise both relay-free and
push-enabled configurations for any change that consumes notification updates.
