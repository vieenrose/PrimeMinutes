---
title: Prime6 v2 Meeting Summarizer (zh-TW)
emoji: 📝
colorFrom: indigo
colorTo: blue
sdk: gradio
sdk_version: 6.34.0
app_file: app.py
python_version: "3.12"
suggested_hardware: zero-a10g
license: other
license_name: posl-1.0
license_link: LICENSE
models:
  - Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT
short_description: Chinese meeting minutes with time anchors and Ask
---

# Prime6 v2 meeting summarizer demo

Meeting audio (upload or microphone) or transcript (`[M:SS] S1: text`) → Traditional Chinese topic minutes with `[M:SS]` anchors, a title, and Ask.

The Space runs the published LiteRT files unchanged with the app's own engine (`engine/`, the LiteRT-LM fork with
fused int8 attention), compiled at start-up for the host CPU and linked to `libLiteRt.so` of `ai-edge-litert` 2.5.0.
Inference is CPU only and uses no ZeroGPU quota; ZeroGPU is only the hosting hardware (`app.py` declares an empty,
never-called `@spaces.GPU` function because that hardware requires one). `sampler.py` and `postproc.py` port SamplerProfile v2.1, restart_guard v2.1 and the v2nocap post-processing.
`apptext.py` ports what the Android app does to the text afterwards (cleanup, Taiwan wording, neutral speaker
wording, title cleaning/fitting rules in `app_title.json`); `zhcc.py` ports the app's span-gated OpenCC converter using
the bundled dictionaries in `opencc/`; the plan line is hidden. A long transcript is split into parts and merged,
and marked moments become a priority note, as in the app. Ask uses the app's retrieval (`retrieval.py`:
EmbeddingGemma 2 270M and BM25, fused). A transcript has no end times, so a chunk ends where the next line starts.
The earlier PyTorch/GPU version is in this repository's history (commit `7ddf241d`).

## Audio

The app's own chain (`audio_native/`: the ggml-free engine of `app/src/main/cpp/nemo`, compiled at start-up; X-ASR
zh-en int8 1920 ms, Sortformer f380, 10 s segments, 300 ms token offset), with `preprocess.h` porting
`GainNormalizer` and `SilenceSkipper`, then `asrpost.py` porting the app's cleanup, long-utterance splitting and
conservative Traditional conversion (`zhcc.transcript_traditional`). Decoding is ffmpeg here, the Android decoder on
the phone.
About 8 % of statements contradicted the transcript in evaluation: check the source.

## Privacy

Recordings and transcripts usually contain other people's voices and words: get their consent, and do not submit
confidential or sensitive content. Processing happens on the Space's server.

| Data | Processing | Removal |
|---|---|---|
| Audio (upload, microphone) and its decoded copy | transcription, speaker numbering (no identification) | when transcription ends, also on failure; never transcribed: within about 70 minutes |
| Uploaded `.txt` | read into the text box | once read |
| Transcript, marks, questions, minutes, answers | summary, title, Ask | not written to files or a database; held in server memory (queue, model state, a cache of up to 512 passages and vectors for Ask) until replaced or restart |
| Logs | numbers and program error messages | Hugging Face's retention |

No training on visitors' data, no transfer to another service by this app (Gradio analytics off). Hugging Face hosts
the Space and its [privacy policy](https://huggingface.co/privacy) applies. The examples are fictional meetings
written for this demo.

## Licence

- **Code of this Space**: Prime Open-Source License (POSL) v1.0, see `LICENSE`. POSL does not license commercial use
  to a licensee whose revenue is USD 1 billion or more.
- **Engine** (`engine/`): copied from the Prime Minutes app and published here under POSL v1.0, like the rest of the
  Space's code (dual licence by the author). The same code also exists under **GPL-3.0** as
  [Luigi/Prime6-mfa-engine](https://huggingface.co/Luigi/Prime6-mfa-engine). Third-party parts (LiteRT-LM fork, LiteRT
  headers) stay Apache-2.0.
- **Audio engine** (`audio_native/`): nemo-x-asr-diarizer, Apache-2.0, Copyright 2026 ShugoAI LLC
  (`audio_native/nemo/LICENSE`, `PROVENANCE.md`; modified for Prime Minutes).
- **Speech model**: [X-ASR zh-en](https://huggingface.co/GilgameshWind/X-ASR-zh-en), Apache-2.0. **Diarization**:
  [nvidia/Nemotron-3-Diarization](https://huggingface.co/nvidia/Nemotron-3-Diarization), OpenMDW-1.1. The converted
  files are downloaded at start-up from `Luigi/primeminutes-nemo-litert`, one matrix from NVIDIA's repository; no
  weights are stored here. OpenCC dictionaries in `opencc/`: upstream files Apache-2.0 (`BYVoid/OpenCC`), Prime Minutes
  custom lists (`STForce`, `STGuard`, `TSForce`, `TWForce`, `TWLexicon`) POSL v1.0.
- **Embedding model** (Ask): [google/embeddinggemma-2](https://huggingface.co/google/embeddinggemma-2), Apache-2.0,
  modified LiteRT files of `Luigi/primeminutes-embed-litert`, downloaded at start-up; no weights stored here.
- **LiteRT** (`libLiteRt.so`, installed from PyPI, not stored here): Apache-2.0.
- Third-party notices for files stored here are in `THIRD_PARTY_NOTICES.md`.
- **Model** ([Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT](https://huggingface.co/Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT)):
  OpenMDW-1.1, base `nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B`. Downloaded at start-up; no weights stored here.

Run elsewhere: `MODEL_DIR=/path/to/model/files python app.py` (needs g++ and about 5–6 GB of RAM for the single shared engine handle plus ASR and Ask embedder).
