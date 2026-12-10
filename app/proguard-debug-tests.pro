# Extra rules for `-PminifyDebug` ONLY (the debug build type in app/build.gradle.kts, when that
# property is present): run the app THROUGH R8 with the RELEASE keep rules (proguard-rules.pro)
# to expose JNI-by-name breakage (e.g. the LiteRT-LM SamplerConfig abort), while keeping our own
# classes intact, because the instrumented tests reference them by their real names and would
# otherwise fail to resolve. Third-party code — notably com.google.ai.edge.litertlm — is still
# minified, which is exactly the surface being verified.
#
# Scope, as of PR #30:
# - This file is a `proguardFiles` entry of the DEBUG type under `-PminifyDebug` only. It is NOT
#   in the release build, and NOT in `-PreleaseSmoke` (that build is the exact release rules under
#   the isolated .androidtest id, debug-signed, for a launch smoke — no test keeps).
# - The androidTest APK itself is minified only when `assembleDebug` and `assembleDebugAndroidTest`
#   run in ONE invocation under `-PminifyDebug`; AGP then applies `testProguardFiles`
#   (proguard-android-test.pro, which only adds a `-dontwarn` for androidx.test's compile-time
#   errorprone annotations) to the test APK. This file never applies to the test APK.
#   Measured again while wiring the item-140 check: what decides it is the PROPERTY, not how the
#   tasks are grouped — `:app:assembleDebugAndroidTest -PminifyDebug --dry-run` puts BOTH
#   minifyDebugWithR8 and minifyDebugAndroidTestWithR8 in the graph (and the test APK shrinks from
#   3202 classes to 2445); without the property neither task exists. So that -dontwarn is needed for
#   any `-PminifyDebug` invocation that builds the test APK, not just the combined one.
# - The keeps below therefore only have to stop R8 from renaming/stripping, in the APP apk, the
#   classes the test runtime reaches by real name (our own classes, the shared Kotlin stdlib the
#   test APK links against, and the Compose/support classes Compose tests call into).
-keep class studio.primeminutes.** { *; }

# The androidTest APK does not bundle the Kotlin stdlib — it links against the app's copy. Under
# R8 the unused parts are gone, so the runner dies with ClassNotFoundException (kotlin.LazyKt)
# before any test runs. Keep it for these verification builds only.
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }

# The instrumented Compose tests (androidx.compose.ui:ui-test-junit4, in the test APK) call into the
# app's copy of Compose and its support libraries by their real names, but R8 drops whatever the app
# itself never uses — the Kotlin interface-default holder InfiniteAnimationPolicy$DefaultImpls,
# androidx.collection.IntSetKt.intSetOf, androidx.tracing.Trace.forceEnableAppTracing — and the first
# createComposeRule() dies with NoClassDefFoundError / NoSuchMethodError. These stay unshrunk in
# these verification builds only (never in release).
-keep class androidx.compose.** { *; }
-keep class androidx.collection.** { *; }
-keep class androidx.tracing.** { *; }

# Checked by scripts/r8-test-refs-check.py, which compares this app APK against the same debug build
# without R8 and fails if a class the instrumented APK references by name disappeared — i.e. exactly
# the device-only failure above, caught before the phone is wired up (scripts/test-on-device.sh
# --minify runs it). Read it as the budget for these three keeps: dropping all three costs 5 classes
# (InfiniteAnimationPolicy$DefaultImpls, PlatformTextInputInterceptor, ui.unit.DpRect,
# ui.viewinterop.AndroidView_androidKt, ui.window.DialogWindowProvider) and ~40 member references, so
# the blanket package keeps are wider than that floor; widening the shrink back would need a device
# run per class, which is why the check and not a narrower rule is what guards this file.
