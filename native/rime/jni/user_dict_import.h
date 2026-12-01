// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
//
// Pure C++17 validation, UTF-16/UTF-8 decoding, and dispatch helpers for
// importing standard Rime user-dictionary text files via librime's
// RimeLeversApi::import_user_dict.

#ifndef DUOIME_RIME_JNI_USER_DICT_IMPORT_H_
#define DUOIME_RIME_JNI_USER_DICT_IMPORT_H_

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>

namespace duoime::rime {

// Stable negative JNI error codes returned by nativeImportUserDict.
// Values >= 0 indicate the number of entries imported by librime.
constexpr int32_t kImportErrInvalidArgs = -1;
constexpr int32_t kImportErrNotInitialized = -2;
constexpr int32_t kImportErrActiveSessions = -3;
constexpr int32_t kImportErrFileNotReadable = -4;
constexpr int32_t kImportErrApiUnavailable = -5;
constexpr int32_t kImportErrNativeFailed = -6;

constexpr size_t kMaxUserDictNameBytes = 240;
constexpr size_t kMaxImportFilePathBytes = 4096;
constexpr uint64_t kMaxImportTextFileBytes = 64ULL * 1024ULL * 1024ULL;

struct NativeImportOutcome {
  bool api_available = false;
  int32_t imported_count = -1;
};

inline void appendUtf8CodePointStrict(std::string& out, uint32_t cp) {
  if (cp <= 0x7Fu) {
    out.push_back(static_cast<char>(cp));
  } else if (cp <= 0x7FFu) {
    out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  } else if (cp <= 0xFFFFu) {
    out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  } else if (cp <= 0x10FFFFu) {
    out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
    out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
  }
}

// Decodes UTF-16 code units into strict RFC 3629 UTF-8. Rejects empty input,
// embedded NUL (U+0000), and unpaired UTF-16 surrogates.
inline bool decodeUtf16ToStrictUtf8(const uint16_t* chars,
                                    size_t len,
                                    std::string* out) {
  if (out == nullptr) {
    return false;
  }
  out->clear();
  if (chars == nullptr || len == 0) {
    return false;
  }
  out->reserve(len * 3u);
  for (size_t i = 0; i < len; ++i) {
    const uint32_t c1 = static_cast<uint32_t>(chars[i]);
    if (c1 == 0u) {
      out->clear();
      return false;
    }
    if (c1 >= 0xD800u && c1 <= 0xDBFFu) {
      if (i + 1 < len) {
        const uint32_t c2 = static_cast<uint32_t>(chars[i + 1]);
        if (c2 >= 0xDC00u && c2 <= 0xDFFFu) {
          const uint32_t cp =
              0x10000u + (((c1 - 0xD800u) << 10) | (c2 - 0xDC00u));
          appendUtf8CodePointStrict(*out, cp);
          ++i;
          continue;
        }
      }
      out->clear();
      return false;
    }
    if (c1 >= 0xDC00u && c1 <= 0xDFFFu) {
      out->clear();
      return false;
    }
    appendUtf8CodePointStrict(*out, c1);
  }
  return true;
}

inline bool isValidUtf8NoNul(const std::string& s) {
  const auto* bytes = reinterpret_cast<const uint8_t*>(s.data());
  const size_t len = s.size();
  size_t i = 0;
  while (i < len) {
    const uint8_t b0 = bytes[i];
    if (b0 == 0x00u) {
      return false;
    }
    if (b0 < 0x80u) {
      i += 1;
    } else if (b0 >= 0xC2u && b0 <= 0xDFu) {
      if (i + 1 >= len || (bytes[i + 1] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 2;
    } else if (b0 == 0xE0u) {
      if (i + 2 >= len || bytes[i + 1] < 0xA0u || bytes[i + 1] > 0xBFu ||
          (bytes[i + 2] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 3;
    } else if ((b0 >= 0xE1u && b0 <= 0xECu) || (b0 >= 0xEEu && b0 <= 0xEFu)) {
      if (i + 2 >= len || (bytes[i + 1] & 0xC0u) != 0x80u ||
          (bytes[i + 2] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 3;
    } else if (b0 == 0xEDu) {
      if (i + 2 >= len || bytes[i + 1] < 0x80u || bytes[i + 1] > 0x9Fu ||
          (bytes[i + 2] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 3;
    } else if (b0 == 0xF0u) {
      if (i + 3 >= len || bytes[i + 1] < 0x90u || bytes[i + 1] > 0xBFu ||
          (bytes[i + 2] & 0xC0u) != 0x80u || (bytes[i + 3] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 4;
    } else if (b0 >= 0xF1u && b0 <= 0xF3u) {
      if (i + 3 >= len || (bytes[i + 1] & 0xC0u) != 0x80u ||
          (bytes[i + 2] & 0xC0u) != 0x80u || (bytes[i + 3] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 4;
    } else if (b0 == 0xF4u) {
      if (i + 3 >= len || bytes[i + 1] < 0x80u || bytes[i + 1] > 0x8Fu ||
          (bytes[i + 2] & 0xC0u) != 0x80u || (bytes[i + 3] & 0xC0u) != 0x80u) {
        return false;
      }
      i += 4;
    } else {
      return false;
    }
  }
  return true;
}

inline bool endsWithAsciiIgnoreCase(const std::string& s, const char* suffix) {
  const size_t suffix_len = std::strlen(suffix);
  if (s.size() < suffix_len) {
    return false;
  }
  const size_t offset = s.size() - suffix_len;
  for (size_t i = 0; i < suffix_len; ++i) {
    unsigned char a = static_cast<unsigned char>(s[offset + i]);
    unsigned char b = static_cast<unsigned char>(suffix[i]);
    if (a >= 'A' && a <= 'Z') {
      a = static_cast<unsigned char>(a - 'A' + 'a');
    }
    if (b >= 'A' && b <= 'Z') {
      b = static_cast<unsigned char>(b - 'A' + 'a');
    }
    if (a != b) {
      return false;
    }
  }
  return true;
}

inline bool isValidUserDictName(const std::string& dict_name) {
  if (dict_name.empty() || dict_name.size() > kMaxUserDictNameBytes) {
    return false;
  }
  if (!isValidUtf8NoNul(dict_name)) {
    return false;
  }
  if (dict_name[0] == '.' || dict_name.find("..") != std::string::npos) {
    return false;
  }
  for (const char ch : dict_name) {
    const auto u = static_cast<unsigned char>(ch);
    if (u < 0x80u) {
      if (u <= 0x20u || u == 0x7Fu) {
        return false;
      }
      switch (ch) {
        case '/':
        case '\\':
        case ':':
        case '*':
        case '?':
        case '"':
        case '<':
        case '>':
        case '|':
          return false;
        default:
          break;
      }
    }
  }
  if (endsWithAsciiIgnoreCase(dict_name, ".userdb") ||
      endsWithAsciiIgnoreCase(dict_name, ".userdb.txt")) {
    return false;
  }
  return true;
}

inline bool isValidImportFilePathSyntax(const std::string& file_path) {
  if (file_path.empty() || file_path.size() > kMaxImportFilePathBytes) {
    return false;
  }
  if (!isValidUtf8NoNul(file_path)) {
    return false;
  }
  for (const char ch : file_path) {
    const auto u = static_cast<unsigned char>(ch);
    if (u < 0x20u || u == 0x7Fu) {
      return false;
    }
  }
  return true;
}

inline bool isReadableRegularFile(const std::string& file_path) {
  std::error_code ec;
  const std::filesystem::path fs_path(file_path);
  const auto st = std::filesystem::status(fs_path, ec);
  if (ec || !std::filesystem::is_regular_file(st)) {
    return false;
  }
  const auto size = std::filesystem::file_size(fs_path, ec);
  if (ec || size > kMaxImportTextFileBytes) {
    return false;
  }
  std::ifstream fin(fs_path, std::ios::in | std::ios::binary);
  return fin.is_open() && fin.good();
}

template <typename NativeImportFn>
int32_t executeUserDictImport(bool initialized,
                              bool has_active_sessions,
                              const std::string& dict_name,
                              const std::string& text_file_path,
                              NativeImportFn&& native_import_fn) {
  if (!isValidUserDictName(dict_name) ||
      !isValidImportFilePathSyntax(text_file_path)) {
    return kImportErrInvalidArgs;
  }
  if (!initialized) {
    return kImportErrNotInitialized;
  }
  if (has_active_sessions) {
    return kImportErrActiveSessions;
  }
  if (!isReadableRegularFile(text_file_path)) {
    return kImportErrFileNotReadable;
  }
  try {
    const NativeImportOutcome outcome =
        native_import_fn(dict_name, text_file_path);
    if (!outcome.api_available) {
      return kImportErrApiUnavailable;
    }
    if (outcome.imported_count < 0) {
      return kImportErrNativeFailed;
    }
    return outcome.imported_count;
  } catch (...) {
    return kImportErrNativeFailed;
  }
}

}  // namespace duoime::rime

#endif  // DUOIME_RIME_JNI_USER_DICT_IMPORT_H_
