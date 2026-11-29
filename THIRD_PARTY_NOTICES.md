# Third-Party Notices

DuoIME is licensed under the BSD-3-Clause License (see `LICENSE`).
This file preserves copyright notices and license texts for upstream open-source components
that DuoIME ports, adapts, or integrates under Option A (100% permissive repository & default binaries).

---

## ShellDeck (`ime-core`, `feedback/`, `Sketch*` ports)

- Upstream: https://github.com/xxb/ShellDeck
- License: MIT (`SPDX-License-Identifier: MIT`)
- Scope:
  - Pure-Kotlin IME core (`:engine-lite` in M1) ported with original MIT headers preserved.
  - Procedural keystroke sound DSP, polyphonic `AudioTrack` mixer, pitch/band router, and capability-tiered haptics engine (`keyboard-ui/src/main/kotlin/dev/duoime/ui/feedback/*`) ported and adapted to `:core` `FeedbackKey` with original MIT headers preserved.
  - Unified handwriting & geometry whiteboard models, shape recognizer, eraser/lasso geometry, undo history, state holder, and Foundation canvas (`core/src/main/kotlin/dev/duoime/core/sketch/SketchModels.kt`, `keyboard-ui/src/main/kotlin/dev/duoime/ui/sketch/*`) ported and adapted for DuoIME in M3-1 with original MIT headers preserved.

### Bundled `:engine-lite` Permissive Dictionary Datasets

The compact offline dictionaries packaged under `engine-lite/src/main/resources/duoime/dict/` (`core_dict.tsv`, `en_words.tsv`, `s2t.tsv`) are derived from the following permissive open-source datasets via ShellDeck:

- **mozillazg/pinyin-data** (https://github.com/mozillazg/pinyin-data)
  - Copyright (c) mozillazg and `pinyin-data` contributors
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text below)
  - Scope: Mandarin character-to-pinyin mappings (`core_dict.tsv`)
- **mozillazg/phrase-pinyin-data** (https://github.com/mozillazg/phrase-pinyin-data)
  - Copyright (c) mozillazg and `phrase-pinyin-data` contributors
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text below)
  - Scope: Mandarin phrase-to-pinyin mappings (`core_dict.tsv`)
- **fxsjy/jieba** (https://github.com/fxsjy/jieba)
  - Copyright (c) 2012 Sun Junyi (fxsjy)
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text below)
  - Scope: Chinese word frequency statistics (`core_dict.tsv`)
- **Wolf Garbe / SymSpell** (https://github.com/wolfgarbe/SymSpell)
  - Copyright (c) Wolf Garbe (`SymSpell` contributors; SCOWL + Google Ngram frequency dictionary)
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text below)
  - Scope: Compact English frequency lexicon (`en_words.tsv`)
- **BYVoid/OpenCC** (https://github.com/BYVoid/OpenCC)
  - Copyright (c) 2010-2024 Carbo Kuo (BYVoid) and OpenCC contributors
  - License: Apache License, Version 2.0 (`SPDX-License-Identifier: Apache-2.0`; full license text included in [`licenses/Apache-2.0.txt`](licenses/Apache-2.0.txt))
  - Scope: `STCharacters.txt` and `STPhrases.txt` Simplified-to-Traditional mappings (`s2t.tsv`)

```text
MIT License

Copyright (c) 2026 ShellDeck Contributors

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

---

## YuyanIme / yuyansdk (Kotlin handwriting pipeline helpers, planned M3)

- Upstream: https://github.com/gurecn/YuyanIme and https://github.com/gurecn/yuyansdk
- License: BSD-3-Clause (`SPDX-License-Identifier: BSD-3-Clause`)
- Scope: Only BSD-3-Clause Kotlin helpers (e.g., handwriting preprocessing/segmentation/CTC decoding in M3). Proprietary prebuilt `.so` binaries (`libyuyanime.so`, `libyuyanwriting.so`), `rec.nb`, `pinyin4j`, and `assets/pinyindb/` are explicitly excluded from DuoIME.

```text
Copyright (c) 2026, 王莹
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

  * Redistributions of source code must retain the above copyright
    notice, this list of conditions and the following disclaimer.

  * Redistributions in binary form must reproduce the above copyright
    notice, this list of conditions and the following disclaimer in
    the documentation and/or other materials provided with the
    distribution.

  * Neither the name of the copyright holder nor the names of its
    contributors may be used to endorse or promote products derived
    from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

---

## Native Rime Engine Pipeline (M2, Option A 100% Permissive)

DuoIME's self-built native Rime library (`libduoime_rime.so`, built reproducibly from source via `native/rime/build_android.sh` and `.github/workflows/build-rime-native.yml` using exact version/SHA-256 pins in `native/rime/versions.env`) links only permissive upstream components:

- **rime/librime** (`1.18.0`, https://github.com/rime/librime)
  - Copyright (c) RIME Developers
  - License: BSD-3-Clause (`SPDX-License-Identifier: BSD-3-Clause`)
  - Scope: Core Rime input method engine linked statically (`ENABLE_LOGGING=OFF`, `BUILD_WITH_ICU=OFF`, `BUILD_MERGED_PLUGINS=ON`).
- **hchunhui/librime-lua** (`6da5d6cedb853380ed1b5b9b6979cb1a9c028353`, https://github.com/hchunhui/librime-lua)
  - Copyright (c) librime-lua contributors
  - License: BSD-3-Clause (`SPDX-License-Identifier: BSD-3-Clause`)
  - Scope: Lua scripting plugin merged statically into `librime`.
- **Lua** (`5.4.9`, https://www.lua.org/)
  - Copyright (c) 1994-2026 Lua.org, PUC-Rio
  - License: MIT (`SPDX-License-Identifier: MIT`)
  - Scope: Embedded Lua 5.4 runtime compiled into `librime-lua`.
- **Boost** (`1.87.0` header-only, https://github.com/boostorg/boost)
  - Copyright (c) Boost contributors
  - License: Boost Software License 1.0 (`SPDX-License-Identifier: BSL-1.0`; full license text included in [`licenses/BSL-1.0.txt`](licenses/BSL-1.0.txt))
  - Scope: Header-only C++ templates with `BOOST_REGEX_STANDALONE` (zero compiled Boost binaries).
- **jbeder/yaml-cpp** (`0.9.0`, https://github.com/jbeder/yaml-cpp)
  - Copyright (c) 2008-2026 Jesse Beder and yaml-cpp contributors
  - License: MIT (`SPDX-License-Identifier: MIT`)
  - Scope: YAML parser/emitter linked statically into `librime`.
- **google/leveldb** (`bb74ef739973a70ca9f0d90788a1da89b788c0ad`, https://github.com/google/leveldb)
  - Copyright (c) 2011 The LevelDB Authors
  - License: BSD-3-Clause (`SPDX-License-Identifier: BSD-3-Clause`)
  - Scope: Local key-value userdb storage linked statically into `librime`.
- **s-yata/marisa-trie** (`0.3.1`, https://github.com/s-yata/marisa-trie)
  - Copyright (c) 2010-2025 Susumu Yata
  - License: Dual-licensed `BSD-2-Clause OR LGPL-2.1-or-later`; **DuoIME explicitly elects `BSD-2-Clause`** (full license text included in [`licenses/BSD-2-Clause.txt`](licenses/BSD-2-Clause.txt))
  - Scope: Compact trie storage shared statically by `librime` and `OpenCC`.
- **BYVoid/OpenCC** (`1.4.2`, https://github.com/BYVoid/OpenCC)
  - Copyright (c) 2010-2026 Carbo Kuo (BYVoid) and OpenCC contributors
  - License: Apache License, Version 2.0 (`SPDX-License-Identifier: Apache-2.0`; full license text included in [`licenses/Apache-2.0.txt`](licenses/Apache-2.0.txt)); bundled header-only helpers (`darts-clone` BSD-2-Clause, `RapidJSON` MIT, `TCLAP` MIT)
  - Scope: Simplified-to-Traditional conversion engine linked statically into `librime`.

---

## Offline Handwriting Recognition Pipeline (M3-2, Option A 100% Permissive)

DuoIME's optional `:engine-handwriting` module runs offline Chinese/mixed handwriting OCR strictly
on-device with zero network permissions and zero telemetry using only permissive upstream components:

- **Microsoft ONNX Runtime Android (`onnxruntime-android`)** (`1.23.2`, https://github.com/microsoft/onnxruntime)
  - Copyright (c) Microsoft Corporation
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text above)
  - Artifact: `com.microsoft.onnxruntime:onnxruntime-android:1.23.2` (Maven Central AAR SHA-256 `82048d1f462218adae4ba76477089ab0ba76093d84f733540066db1a8ba6b827`, 16 KB ELF aligned `arm64-v8a`, zero manifest permissions/providers; `1.29.0+` is explicitly excluded due to telemetry/network manifest injection).
  - Scope: On-device neural network runtime (`libonnxruntime.so`, `libonnxruntime4j_jni.so`) isolated inside `:engine-handwriting`.
- **PaddlePaddle / PaddleOCR (`PP-OCRv5_mobile_rec_onnx` & `ppocrv5_dict.txt`)**
  - Upstream Model: https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx (commit `ed152b8b495f84de93cda5709d768548a9127622`, `inference.onnx` SHA-256 `da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092`)
  - Upstream Dictionary: https://github.com/PaddlePaddle/PaddleOCR (commit `a38c087bcb2579f9ccc2068aea02ec893b1c2311`, `ppocr/utils/dict/ppocrv5_dict.txt` SHA-256 `d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b`)
  - Copyright (c) PaddlePaddle Authors
  - License: Apache License, Version 2.0 (`SPDX-License-Identifier: Apache-2.0`; full license text included in [`licenses/Apache-2.0.txt`](licenses/Apache-2.0.txt))
  - Scope: Fetched externally at build time via `scripts/fetch_handwriting_model.sh` (pinned in `native/handwriting/model.env`, never committed to git) and packaged as offline assets under `assets/duoime/handwriting/`.

---

## Offline Voice Recognition Pipeline (M4-2, Option A 100% Permissive)

DuoIME's optional `:engine-voice-offline` module executes local speech-to-text strictly on-device
with zero network permissions, zero storage permissions, and zero bundled voice model weights:

- **Microsoft ONNX Runtime Android (`onnxruntime-android`)** (`1.23.2`, https://github.com/microsoft/onnxruntime)
  - Copyright (c) Microsoft Corporation
  - License: MIT (`SPDX-License-Identifier: MIT`; see MIT License text above)
  - Scope: Shared with `:engine-handwriting` (`1.23.2`, 16 KB ELF aligned `arm64-v8a`, zero telemetry/network permissions).
- **Pure-Kotlin Kaldi Fbank + LFR + CMVN & CTC/NAT Decoder Compatibility**
  - Mathematical frontend and ONNX metadata/tensor contract compatibility references Apache-2.0 upstream specifications from **k2-fsa/kaldi-native-fbank** (https://github.com/csukuangfj/kaldi-native-fbank) and **k2-fsa/sherpa-onnx** (https://github.com/k2-fsa/sherpa-onnx), implemented cleanly from scratch in Kotlin with zero copied native binaries or `.so` files.
- **User-Imported Optional Offline Voice Weights (Never Bundled or Committed)**
  - **Paraformer-zh** (`csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14`): Apache License, Version 2.0 (user-imported via Android SAF into app-private storage).
  - **SenseVoice-Small** (`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`): governed by the non-OSI `FunASR Model Open Source License Agreement v1.1`; never committed to git or bundled in default binaries and gated behind an upfront license notice dialog when imported by the user.

---

## Online Voice Recognition, LLM Polish & Verified Model Download (M4-3, `online` flavor only)

DuoIME's optional `:engine-voice-online` pure-JVM module is compiled **exclusively** into `:app`'s
opt-in `online` flavor (`onlineImplementation`) and introduces **zero new third-party dependencies**:

- **HTTP Transport**: Pure JDK `java.net.HttpURLConnection` + `kotlinx-coroutines-core` + `kotlinx-serialization-json` (zero OkHttp, zero Retrofit, zero telemetry SDKs).
- **Secret Storage**: Platform `AndroidKeyStore` AES-256-GCM (Android API 26+) writing encrypted payloads to `noBackupFilesDir/duoime/voice/secrets.enc` with owner-only `0600` permissions (zero external crypto libraries).
- **Optional User-Initiated HTTPS Offline Model Downloads (Never Bundled or Committed)**:
  - **SenseVoice-Small (int8)** (`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`, pinned commit `2365baeacb507f821a0c8120fcee3d484dba7a07`, `model.int8.onnx` SHA-256 `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51`, `tokens.txt` SHA-256 `f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc`): governed by the non-OSI `FunASR Model Open Source License Agreement v1.1`; gated behind an explicit upfront license consent dialog before any network transfer.
  - **Paraformer-zh (int8)** (`csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14`, pinned commit `def027084691107096b5ebba69785756d63de6c5`, `model.int8.onnx` SHA-256 `f36a0433bcf096bd6d6f11b80a3ac8bed110bdca632fe0d731df8d1a84475945`, `tokens.txt` SHA-256 `59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6`): Apache License, Version 2.0.

---

## Excluded Copyleft & Non-Permissive Upstream Packs

Copyleft Rime upstream packages (`rime-prelude`, `rime-essay`, `rime-luna-pinyin` under LGPL-3.0;
`rime-ice` / `rime-frost` under GPL-3.0) and non-OSI voice weights (such as `SenseVoice-Small`) are
never committed to this repository or bundled in default binaries; optional user dictionaries and
offline voice models remain strictly user-initiated local SAF imports (or opt-in HTTPS downloads in
the `online` flavor) with upfront license notices.
