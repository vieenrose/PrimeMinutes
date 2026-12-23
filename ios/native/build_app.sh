#!/bin/bash
# Prime Minutes.app for the iOS simulator without an Xcode project (swiftc + hand-made bundle).
# DEV=1 keeps the VOX_* test hooks and the Sample button (off in release builds).
#   build_app.sh [iphonesimulator x86_64]   after build_ios.sh + build_nemo_lib.sh
# Share extension (0.60.0): off, because App Group group.tw.com.pesi.primeminutes is not assigned on team QGKL6RDGM3.
# Other apps reach Prime Minutes through CFBundleDocumentTypes instead. This script never builds the .appex (only
# Xcode does). To turn it back on once the group is assigned:
#   1. ios/Xcode project.pbxproj: T1 dependencies = (D1, D2); "Embed Foundation Extensions" files = (BF4, BF11)
#   2. cp ios/Xcode/PrimeMinutes.appgroup.entitlements ios/Xcode/PrimeMinutes.entitlements
#   3. re-sign with an entitlements file that has the group, and re-sign the .appex with its own entitlements
set -e
SDK=${1:-iphonesimulator}; ARCH=${2:-x86_64}
ROOT=$(cd "$(dirname "$0")/../.." && pwd); B=$ROOT/build-ios/$SDK-$ARCH; C=$B/crispasr; A=$ROOT/ios/App
APP=$B/PrimeMinutes.app; rm -rf $APP; mkdir -p $APP/Frameworks
T=$ARCH-apple-ios17.0$(if [ $SDK = iphonesimulator ]; then echo -simulator; fi)
MFA=; FW=$HOME/work/cl/CLiteRTLM.xcframework/ios-arm64
LRT=$HOME/work/litert-build/out-lib/libLiteRt.so   # x86_64 simulator LiteRT, see native/litert_x86_sim/
if [ $SDK = iphonesimulator ] && [ -f $LRT ]; then MFA="$B/libprimeminutes-mfa.a $(find $B -name 'libsentencepiece*.a' | head -1) $LRT"; fi
# arm64 (device or Apple-silicon simulator): CLiteRTLM.xcframework slice, stock LiteRT inside
if [ $ARCH = arm64 ]; then
  [ $SDK = iphonesimulator ] && FW=$HOME/work/cl/CLiteRTLM.xcframework/ios-arm64-simulator
  MFA="$B/libprimeminutes-mfa.a $(find $B -name 'libsentencepiece*.a' | head -1) -F$FW -framework CLiteRTLM"
fi
# The shipped speech engine is litert_host (Engine.swift), which needs the ggml-free host X-ASR (xasr_host.cc):
# ggml-free is the default. NOGGML= (set, empty) builds the old ggml/CrispASR variant for VOX_NEMO_BACKEND=ggml.
NOGGML=${NOGGML-1}
if [ -n "$NOGGML" ]; then GGML=; AUDLIB=; else GGML="$C/src/libxasr.a $C/src/libcrispasr-core.a $C/ggml/src/libggml.a $C/ggml/src/libggml-cpu.a $C/ggml/src/libggml-base.a"; AUDLIB="-L$B/audiocpp/bin -laudiocpp"; fi
# App Intents (RecordIntent.swift, RecordShortcuts.swift): swiftc writes the intents' constant values, then
# appintentsmetadataprocessor turns them into Metadata.appintents (what Xcode does for a target with sources):
# without it Siri, Shortcuts, Spotlight and the Control Center control do not see "Record with Prime Minutes".
echo '["AnyResolverProviding","AppEntity","AppEnum","AppExtension","AppIntent","AppIntentsPackage","AppShortcutProviding","AppShortcutsProvider","DynamicOptionsProvider","EntityQuery","ExtensionPointDefining","IntentValueQuery","Resolver","TransientEntity","_AssistantIntentsProvider","_GenerativeFunctionExtractable","_IntentValueRepresentable"]' > $B/const_extract_protocols.json
# The intents only depend on AppIntents: compiled apart (whole-module, the mode that writes constant values) so the
# app's own compile stays as it was; the throwaway library is only there for the extraction.
xcrun --sdk $SDK swiftc -parse-as-library -O -wmo -module-name PrimeMinutes -emit-const-values -emit-const-values-path $B/PrimeMinutes.swiftconstvalues \
  -Xfrontend -const-gather-protocols-file -Xfrontend $B/const_extract_protocols.json -target $T $A/RecordIntent.swift $A/RecordShortcuts.swift -emit-library -o $B/intents-extract.dylib
xcrun --sdk $SDK swiftc -parse-as-library -O -strict-concurrency=complete $([ -n "$MFA" ] && echo -DVOX_REAL_READER) $([ -n "$DEV" ] && echo -DVOX_DEV) -target $T -import-objc-header $A/Bridging.h -Xcc -I$ROOT/ios/native -Xcc -I$ROOT/ios/native/mfa \
  $A/App.swift $A/ShareInbox.swift $A/ActivityPlan.swift $A/RecordActivity.swift $A/LiveActivity.swift $A/PlaybackAids.swift $A/PowerPolicy.swift $A/ToastQueue.swift $A/Toasts.swift $A/Power.swift $A/Support.swift $A/BackgroundWork.swift $A/MeetingScreen.swift $A/SessionLibrary.swift $A/ModelDownloads.swift $A/JobRunner.swift $A/VoxTokens.swift $A/VoxPalette.swift $A/UiText.swift $A/Capture.swift $A/Imports.swift $A/SettingsView.swift $A/PodcastView.swift $A/Engine.swift $A/Transcript.swift $A/Library.swift $A/UserEdits.swift $A/AudioDecode.swift $A/AudioPrep.swift $A/LongUtteranceSplitter.swift $A/BoundaryEdits.swift $A/BoundaryEditor.swift $A/OpenCC.swift $A/Queue.swift $A/QueueResume.swift $A/SeamStitcher.swift $A/SpeakerRefs.swift $A/Podcast.swift $A/Subscriptions.swift $A/SubscriptionsView.swift $A/LibrarySources.swift $A/LibrarySourcesView.swift $A/LibraryCollections.swift $A/LibraryCollectionsView.swift $A/VideoLinks.swift $A/Licenses.swift $A/HwStatus.swift $A/AgentPanel.swift $A/SessionFileCore.swift $A/SessionFile.swift $A/Export.swift $A/SessionSearchHelpers.swift $A/SessionSummaryHelpers.swift $A/SessionTranscriptHelpers.swift $A/SessionView.swift $A/Markdown.swift $A/LibraryView.swift $A/CaptureView.swift $A/CaptureSearchView.swift $A/LiveTranscriptSearch.swift $A/KeywordAlertMatcher.swift $A/KeywordAlerts.swift $A/KeywordAlertSettings.swift $A/DevCaptureDemo.swift $A/Settings.swift $A/Recorder.swift $A/ModelStore.swift $A/BackgroundDownload.swift $A/AsrRegistry.swift $A/Embed.swift $A/EmbedGate.swift $A/Keywords.swift $A/AskSelect.swift $A/AskCite.swift $A/Ask.swift $A/MeetingSearch.swift $A/People.swift $A/PeopleStore.swift $A/PeopleViews.swift $A/PersonContact.swift $A/OSContacts.swift $A/NoteCites.swift $A/ShareCore.swift $A/CiteWindow.swift $A/CitePreview.swift $A/ShareSheet.swift $A/ShareDocx.swift $A/ScreenScript.swift $A/Voice.swift $A/VoiceStore.swift $A/VoiceGeneration.swift $A/VoiceViews.swift $A/RecordIntent.swift $A/RecordShortcuts.swift $A/Reader/*.swift -o $APP/PrimeMinutes \
  $B/libprimeminutes-nemo.a $MFA $GGML \
  $AUDLIB -lc++ -Xlinker -rpath -Xlinker @executable_path/Frameworks
echo $B/PrimeMinutes.swiftconstvalues > $B/constvals.list; ls $A/RecordIntent.swift $A/RecordShortcuts.swift > $B/sources.list; : > $B/empty.list
xcrun appintentsmetadataprocessor --output $APP --toolchain-dir "$(xcode-select -p)/Toolchains/XcodeDefault.xctoolchain" --module-name PrimeMinutes \
  --sdk-root "$(xcrun --sdk $SDK --show-sdk-path)" --xcode-version "$(xcodebuild -version | awk '/Build version/{print $3}')" --platform-family iOS \
  --deployment-target 17.0 --target-triple $T --binary-file $APP/PrimeMinutes --source-file-list $B/sources.list --metadata-file-list $B/empty.list \
  --static-metadata-file-list $B/empty.list --swift-const-vals-list $B/constvals.list --deployment-aware-processing --force
[ -d $APP/Metadata.appintents ] || { echo "error: no Metadata.appintents"; exit 1; }
[ -n "$NOGGML" ] || cp -L $B/audiocpp/bin/libaudiocpp.0.dylib $APP/Frameworks/libaudiocpp.0.dylib
if [ $SDK = iphonesimulator ] && [ -f $LRT ]; then cp $LRT $APP/Frameworks/; fi
if [ $ARCH = arm64 ]; then cp -R $FW/CLiteRTLM.framework $APP/Frameworks/; fi
cp $A/Info.plist $A/Resources/PrivacyInfo.xcprivacy $A/Resources/AppIcon60x60@2x.png $A/Resources/AppIcon60x60@3x.png $A/Resources/sample.wav $A/Resources/pre_encode_512x1024.f32 $APP/
cp -R $A/Resources/opencc $A/Resources/sampler_profile $A/Resources/model_cards $A/Resources/speaker_cards $A/Resources/en.lproj $A/Resources/zh-Hant.lproj $A/Resources/zh-Hans.lproj $APP/
# App icon from the asset catalog (App Store: Assets.car + CFBundleIconName; also writes AppIcon60x60@2x/@3x.png)
xcrun actool $A/Resources/Assets.xcassets --compile $APP --platform $SDK --minimum-deployment-target 17.0 --target-device iphone \
  --app-icon AppIcon --output-partial-info-plist $B/assetcatalog-info.plist --output-format human-readable-text >/dev/null
/usr/libexec/PlistBuddy -c "Add :UIDeviceFamily array" -c "Add :UIDeviceFamily:0 integer 1" $APP/Info.plist
codesign -f -s - $APP/Frameworks/*.framework $APP 2>/dev/null || codesign -f -s - $APP   # the simulator refuses unsigned bundles
echo "built $APP"
