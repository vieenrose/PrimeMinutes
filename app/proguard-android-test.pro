# Rules for the instrumentation APK itself when `-PminifyDebug` also minifies it
# (`assembleDebug assembleDebugAndroidTest` in one invocation). Never part of a release build.
#
# androidx.test's own helpers reference these compile-time-only annotation classes, which no
# artifact ships at runtime; R8 treats the missing references as errors without this.
-dontwarn com.google.errorprone.annotations.**
