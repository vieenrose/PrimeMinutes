#!/bin/bash
# Reader parity on a macOS host (Swift toolchain only): ios/tests/run.sh
set -e
D=$(cd "$(dirname "$0")" && pwd); O=${TMPDIR:-/tmp}/vox-reader-tests; mkdir -p $O
R=$D/../App/Reader
swiftc -parse-as-library -O $D/../App/Keywords.swift $D/KeywordsTests.swift -o $O/keywords-tests
$O/keywords-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/DownloadPlan.swift $D/GuardAndPlanTests.swift -o $O/guard-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/guard-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/TitleFitTests.swift -o $O/title-fit-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/title-fit-tests $D/golden
swiftc -parse-as-library -O $R/MfaCompute.swift $R/ResumePlan.swift $D/EngineAndResumeTests.swift -o $O/engine-tests
$O/engine-tests
swiftc -parse-as-library -O $D/../App/AskSelect.swift $R/ReaderProtocol.swift $D/AskSelectTests.swift -o $O/ask-select-tests
$O/ask-select-tests
swiftc -parse-as-library -O $D/../App/AskSelect.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/AskAbstentionTests.swift -o $O/ask-abstention-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/ask-abstention-tests
swiftc -parse-as-library -O $D/../App/People.swift $D/PeopleTests.swift -o $O/people-tests
$O/people-tests
swiftc -parse-as-library -O $D/../App/AsrRegistry.swift $D/AsrRegistryTests.swift -o $O/asr-registry-tests
$O/asr-registry-tests
swiftc -parse-as-library -O $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/BoundaryEditsTests.swift -o $O/boundary-tests
$O/boundary-tests
swiftc -parse-as-library -O $D/../App/People.swift $D/../App/Voice.swift $D/VoiceTests.swift -o $O/voice-tests
VOX_SPEAKER_CARDS=$D/../App/Resources/speaker_cards $O/voice-tests
swiftc -parse-as-library -O $D/../App/People.swift $D/../App/Voice.swift $D/../App/VoiceGeneration.swift $D/VoiceGenerationTests.swift -o $O/voice-gen-tests
$O/voice-gen-tests
swiftc -parse-as-library -O $D/../App/NoteCites.swift $D/../App/ShareCore.swift $D/../App/ShareDocx.swift $D/ShareCoreTests.swift -o $O/share-core-tests
SHARE_DOCX_OUT=$O/sample.docx $O/share-core-tests
swiftc -parse-as-library -O $D/../App/SummaryCard.swift $D/../App/SummaryCardPages.swift $D/SummaryCardTests.swift -o $O/summary-card-tests
$O/summary-card-tests
swiftc -parse-as-library -O $D/../App/MeetingSearch.swift $D/MeetingSearchTests.swift -o $O/meeting-search-tests
$O/meeting-search-tests
swiftc -parse-as-library -O $D/../App/EmbedGate.swift $D/EmbedGateTests.swift -o $O/embed-gate-tests
$O/embed-gate-tests
swiftc -parse-as-library -O $R/ReaderGate.swift $D/ReaderGateTests.swift -o $O/reader-gate-tests
$O/reader-gate-tests
swiftc -parse-as-library -O $D/../App/People.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/../App/SeamStitcher.swift $D/../App/SpeakerRefs.swift $D/SeamAndRefsTests.swift -o $O/seam-refs-tests
$O/seam-refs-tests
swiftc -parse-as-library -O $D/../App/AudioDecode.swift $D/PrimingTests.swift -o $O/priming-tests
$O/priming-tests
swiftc -parse-as-library -O $D/../App/People.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/../App/SpeakerRefs.swift $D/LiveRenameTests.swift -o $O/live-rename-tests
$O/live-rename-tests
swiftc -parse-as-library -O $D/../App/OpenCC.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/OpenCCTests.swift -o $O/opencc-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc $O/opencc-tests $D/golden
swiftc -parse-as-library -O $D/../App/BackgroundDownload.swift $D/BackgroundDownloadTests.swift -o $O/bg-download-tests
$O/bg-download-tests
swiftc -parse-as-library -O $D/../App/Subscriptions.swift $D/SubscriptionsTests.swift -o $O/subscriptions-tests
$O/subscriptions-tests
swiftc -parse-as-library -O $D/../App/UserEdits.swift $D/UserEditsTests.swift -o $O/user-edits-tests
$O/user-edits-tests
swiftc -parse-as-library -O $D/../App/SessionFileCore.swift $D/../App/OpenCC.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/SessionShareTests.swift -o $O/session-share-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc $O/session-share-tests $D/golden_share
swiftc -parse-as-library -O $D/../App/SessionFileCore.swift $D/SessionRobustnessTests.swift -o $O/session-robust-tests
$O/session-robust-tests $D/golden_share
swiftc -parse-as-library -O $D/../App/AudioDecode.swift $D/MediaImportTests.swift -o $O/media-import-tests
$O/media-import-tests
swiftc -parse-as-library -O $D/../App/ShareInbox.swift $D/InboxSweepTests.swift -o $O/inbox-sweep-tests
$O/inbox-sweep-tests
swiftc -parse-as-library -O $D/../App/VideoLinks.swift $D/VideoLinksTests.swift -o $O/video-links-tests
$O/video-links-tests
swiftc -parse-as-library -O $D/../App/LibrarySources.swift $D/LibrarySourcesTests.swift -o $O/library-sources-tests
$O/library-sources-tests
swiftc -parse-as-library -O $D/../App/LibrarySources.swift $D/../App/LibraryCollections.swift $D/LibraryCollectionsTests.swift -o $O/library-collections-tests
$O/library-collections-tests
swiftc -parse-as-library -O $D/../App/Subscriptions.swift $D/BackgroundCheckTests.swift -o $O/bg-check-tests
$O/bg-check-tests
swiftc -parse-as-library -O $D/../App/OpenCC.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/../App/NoteCites.swift $D/../App/ShareCore.swift $D/../App/ShareDocx.swift $D/ExportScriptTests.swift -o $O/export-script-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc EXPORT_SCRIPT_OUT=$O $O/export-script-tests
swiftc -parse-as-library -O $D/../App/OpenCC.swift $D/../App/ScreenScript.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/ScreenScriptTests.swift -o $O/screen-script-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc $O/screen-script-tests
swiftc -parse-as-library -O $D/../App/QueueResume.swift $D/QueueResumeTests.swift -o $O/queue-resume-tests
$O/queue-resume-tests
swiftc -parse-as-library -O $D/../App/ShareCore.swift $D/../App/CiteWindow.swift $D/CiteWindowTests.swift -o $O/cite-window-tests
$O/cite-window-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/ReaderWorker.swift $D/ReaderWorkerTests.swift -o $O/reader-worker-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/reader-worker-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/ReaderWorker.swift $R/BriefGuard.swift $R/BriefWriter.swift $R/OnePassLane.swift $D/../App/PlaybackAids.swift $R/RestartGuard.swift $R/RestartGuardV21.swift $R/PostProcV2.swift $R/OptionCDecoder.swift $R/ReaderGate.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/OnePassTests.swift $D/RestartGuardTests.swift -o $O/one-pass-tests
VOX_RG_VECTORS=$D/golden/restart_guard VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/one-pass-tests $D/../App/Resources
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/ReaderWorker.swift $R/BriefGuard.swift $R/BriefWriter.swift $R/OnePassLane.swift $D/../App/PlaybackAids.swift $R/RestartGuard.swift $R/RestartGuardV21.swift $R/PostProcV2.swift $R/OptionCDecoder.swift $R/ReaderGate.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/Prime8TitleTests.swift -o $O/prime8-title-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/prime8-title-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/ReaderGate.swift $D/Prime6ReviewTests.swift -o $O/prime6-review-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/prime6-review-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/ReaderWorker.swift $R/BriefGuard.swift $R/BriefWriter.swift $R/OnePassLane.swift $D/../App/PlaybackAids.swift $R/RestartGuard.swift $R/RestartGuardV21.swift $R/PostProcV2.swift $R/OptionCDecoder.swift $R/ReaderGate.swift $D/../App/SpeakerRefs.swift $D/../App/People.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $D/CarbonFixTests.swift -o $O/carbon-fix-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/carbon-fix-tests $D/golden
clang++ -std=c++17 -O2 -ffp-contract=off -I$D/../native/mfa $D/../native/mfa/sampler.cc $D/../native/mfa/decode_ctl.cc $D/SamplerTests.cpp -o $O/sampler-tests
$O/sampler-tests

swiftc -parse-as-library -O $R/SummaryProgress.swift $D/JobProgressAllocatorTests.swift -o $O/job-progress-tests
$O/job-progress-tests
swiftc -parse-as-library -O $R/SummaryStreamSanitizer.swift $D/SummaryStreamSanitizerTests.swift -o $O/stream-sanitizer-tests
$O/stream-sanitizer-tests
swiftc -parse-as-library -O $R/SummaryProgress.swift $D/RealtimeSummaryStateTests.swift -o $O/realtime-summary-state-tests
$O/realtime-summary-state-tests
swiftc -parse-as-library -O $D/../App/FindReplace.swift $D/../App/FindReplaceSession.swift $D/../App/ScreenScript.swift $D/../App/OpenCC.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/FindReplaceTests.swift -o $O/find-replace-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc $O/find-replace-tests
swiftc -parse-as-library -O $D/../App/LiveTranscriptSearch.swift $D/../App/OpenCC.swift $D/../App/Transcript.swift $D/../App/BoundaryEdits.swift $D/../App/LongUtteranceSplitter.swift $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/LiveTranscriptSearchTests.swift -o $O/live-search-tests
VOX_OPENCC_DIR=$D/../App/Resources/opencc $O/live-search-tests
swiftc -parse-as-library -O $D/../App/KeywordAlertMatcher.swift $D/KeywordAlertMatcherTests.swift -o $O/keyword-alert-tests
$O/keyword-alert-tests
swiftc -parse-as-library -O $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $R/RestartGuard.swift $R/RestartGuardV21.swift $R/PostProcV2.swift $D/RC2V21Tests.swift -o $O/rc2-v21-tests
VOX_RG_VECTORS=$D/golden/restart_guard VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/rc2-v21-tests
# ModelStore uses UIKit: built for Mac Catalyst, run as a plain command.
SDK=$(xcrun --sdk macosx --show-sdk-path); CAT=$SDK/System/iOSSupport
swiftc -parse-as-library -O -sdk $SDK -target $(uname -m)-apple-ios17.0-macabi -Fsystem $CAT/System/Library/Frameworks -I $CAT/usr/lib/swift -L $CAT/usr/lib/swift \
  $D/../App/ModelStore.swift $D/../App/BackgroundDownload.swift $D/../App/AsrRegistry.swift $R/DownloadPlan.swift $R/ReaderGate.swift \
  $R/ModelCard.swift $R/SummaryProgress.swift $R/SummaryStreamSanitizer.swift $R/ReaderLlm.swift $R/ReaderProtocol.swift $D/PrimeSourceMoveTests.swift -o $O/prime-source-move-tests
VOX_MODEL_CARDS=$D/../App/Resources/model_cards $O/prime-source-move-tests
# Localizations: each Localizable.strings parses, and all three have the same keys.
L10N=$D/../App/Resources; plutil -lint -s $L10N/*.lproj/Localizable.strings
for l in zh-Hant zh-Hans; do diff <(plutil -convert xml1 -o - $L10N/en.lproj/Localizable.strings | grep -o '<key>[^<]*</key>' | sort) \
  <(plutil -convert xml1 -o - $L10N/$l.lproj/Localizable.strings | grep -o '<key>[^<]*</key>' | sort) > /dev/null || { echo "Localizable.strings: $l keys differ from en"; exit 1; }; done
for f in $D/../App/Resources/*.lproj/*.strings $D/../Widget/*.lproj/*.strings $D/../Share/*.lproj/*.strings; do
  dup=$(grep -oE '^"[^"]+"[[:space:]]*=' "$f" | sort | uniq -d); [ -z "$dup" ] || { echo "$f: duplicate keys: $dup"; exit 1; }; done
if grep '應用程序' $D/../{App/Resources,Widget,Share}/zh-Hant.lproj/*.strings; then echo "zh-Hant: 應用程序 (Taiwan: 應用程式)"; exit 1; fi
echo "localizations: $(ls -d $L10N/*.lproj | wc -l | tr -d ' ') Localizable.strings valid, keys identical"
# The extensions' strings (their own bundles): same keys in all three, same glossary as the app.
for t in Widget Share; do d=$D/../$t; plutil -lint -s $d/*.lproj/Localizable.strings
  for l in zh-Hant zh-Hans; do diff <(plutil -convert xml1 -o - $d/en.lproj/Localizable.strings | grep -o '<key>[^<]*</key>' | sort) \
    <(plutil -convert xml1 -o - $d/$l.lproj/Localizable.strings | grep -o '<key>[^<]*</key>' | sort) > /dev/null || { echo "$t: $l keys differ from en"; exit 1; }; done
  if grep -E '筆記|笔记' $d/*.lproj/Localizable.strings || grep -E '逐字稿|场次|资料库' $d/zh-Hans.lproj/Localizable.strings; then echo "$t: banned word"; exit 1; fi
done
echo "extension localizations: keys identical, glossary kept"
