// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

/**
 * Constants and tensor contract metadata for DuoIME's offline PP-OCRv5 handwriting engine.
 */
public object HandwritingEngineMetadata {
    public const val ENGINE_ID: String = "ppocrv5-onnx"
    public const val ASSET_ROOT_PATH: String = "duoime/handwriting"
    public const val MODEL_FILE_NAME: String = "inference.onnx"
    public const val DICT_FILE_NAME: String = "ppocrv5_dict.txt"
    public const val MANIFEST_FILE_NAME: String = "manifest.json"

    public const val INPUT_TENSOR_NAME: String = "x"
    public const val OUTPUT_TENSOR_NAME: String = "fetch_name_0"

    public const val INPUT_HEIGHT: Int = 48
    public const val MIN_INPUT_WIDTH: Int = 64
    public const val MAX_INPUT_WIDTH: Int = 960
    public const val WIDTH_ALIGNMENT: Int = 32

    public const val EXPECTED_DICT_LINES: Int = 18_383
    public const val EXPECTED_CLASS_COUNT: Int = 18_385
    public const val DEFAULT_INTRA_OP_THREADS: Int = 2
    public const val CUSTOM_MODEL_ID: String = "custom-handwriting"
    public const val LEGACY_MODEL_ID: String = "legacy-handwriting"
}
