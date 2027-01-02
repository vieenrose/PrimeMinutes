# Third-party code stored in this Space

Models, LiteRT, ffmpeg and the Python packages are downloaded or installed at build/start-up; they are not stored here
and keep their own licences (see README).

| Files | From | Licence |
|---|---|---|
| `engine/mfa/third_party/litert/` | google-ai-edge/LiteRT v2.2.0 headers, (c) Google LLC | Apache-2.0 (`engine/mfa/third_party/LICENSE-LiteRT`) |
| `engine/mfa/` parts (see `PROVENANCE.md`) | LiteRT-LM fork (vieenrose/LiteRT-LM), upstream (c) Google LLC | Apache-2.0 (same text) |
| `audio_native/nemo/` engine, fusion | nemo-x-asr-diarizer, (c) 2026 ShugoAI LLC, modified | Apache-2.0 (`audio_native/nemo/LICENSE`) |
| `audio_native/nemo/diar_host.cc` | ported from audio.cpp, (c) 2026 ShugoAI LLC | Apache-2.0 (same text) |
| `audio_native/nemo/kaldi_fbank.*`, `hostxasr/xasr.h`, `xasr_host.cc`, `diar_crispasr.h` | CrispASR (xasr_host.cc is a port) | MIT, below |
| `opencc/{STCharacters,STPhrases,TSCharacters,TSPhrases,TWVariants,TWVariantsPhrases}.txt` | Open Chinese Convert ([BYVoid/OpenCC](https://github.com/BYVoid/OpenCC)) | Apache-2.0 (`engine/mfa/third_party/LICENSE-LiteRT`) |

Prime Minutes' custom dictionary lists (`opencc/{STForce,STGuard,TSForce,TWForce,TWLexicon}.txt`) stay under POSL v1.0 (`LICENSE`).

## CrispASR (MIT)

```
MIT License

Copyright (c) 2023-2026 The ggml authors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
