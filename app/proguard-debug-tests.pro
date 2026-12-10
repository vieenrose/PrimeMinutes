# Extra rules for `-PminifyDebug`: run the app THROUGH R8 (to expose JNI-by-name breakage) while
# keeping our own classes intact, because the instrumented tests reference them by their real names
# and would otherwise fail to resolve. Third-party code — notably com.google.ai.edge.litertlm — is
# still minified, which is exactly the surface being verified.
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
