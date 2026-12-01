// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
//
// Standalone C++17 host unit tests for duoime::rime user-dictionary import
// validation, strict UTF-16/UTF-8 decoding, and JNI dispatch guards.

#include "user_dict_import.h"

#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

int g_failures = 0;

void expectTrue(bool cond, const char* expr, int line) {
  if (!cond) {
    std::cerr << "FAIL (line " << line << "): " << expr << '\n';
    ++g_failures;
  }
}

#define EXPECT_TRUE(expr) expectTrue((expr), #expr, __LINE__)
#define EXPECT_FALSE(expr) expectTrue(!(expr), "!" #expr, __LINE__)
#define EXPECT_EQ(actual, expected) \
  expectTrue(((actual) == (expected)), #actual " == " #expected, __LINE__)

struct TempDirGuard {
  std::filesystem::path dir;
  explicit TempDirGuard(const char* name) {
    dir = std::filesystem::temp_directory_path() / name;
    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
    std::filesystem::create_directories(dir, ec);
  }
  ~TempDirGuard() {
    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
  }
};

void testStrictUtf16Decoding() {
  std::string out;

  // Empty and null inputs fail.
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(nullptr, 0, &out));
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(nullptr, 3, &out));
  const uint16_t ascii[] = {'a', 'b', 'c'};
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(ascii, 0, &out));
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(ascii, 3, nullptr));

  // Valid ASCII + BMP CJK + supplementary CJK Ext-B (U+20000) + emoji (U+1F600).
  const uint16_t unicode[] = {
      'd', 'i', 'c', 't', '_', 0x4F60, 0x597D, 0xD840, 0xDC00, 0xD83D, 0xDE00};
  EXPECT_TRUE(duoime::rime::decodeUtf16ToStrictUtf8(
      unicode, sizeof(unicode) / sizeof(unicode[0]), &out));
  EXPECT_EQ(out, "dict_\xE4\xBD\xA0\xE5\xA5\xBD\xF0\xA0\x80\x80\xF0\x9F\x98\x80");
  EXPECT_TRUE(duoime::rime::isValidUtf8NoNul(out));

  // Embedded NUL is rejected.
  const uint16_t with_nul[] = {'a', 0, 'b'};
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(with_nul, 3, &out));
  EXPECT_TRUE(out.empty());

  // Unpaired high surrogate at end and followed by non-low surrogate are rejected.
  const uint16_t lone_high_end[] = {'a', 0xD800};
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(lone_high_end, 2, &out));
  const uint16_t lone_high_mid[] = {0xD800, 'x'};
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(lone_high_mid, 2, &out));

  // Unpaired low surrogate is rejected.
  const uint16_t lone_low[] = {'a', 0xDC00};
  EXPECT_FALSE(duoime::rime::decodeUtf16ToStrictUtf8(lone_low, 2, &out));
}

void testUtf8AndDictNameValidation() {
  // Valid dict names: standard ASCII, dots (non-leading), hyphens, Unicode.
  EXPECT_TRUE(duoime::rime::isValidUserDictName("duoime_pinyin"));
  EXPECT_TRUE(duoime::rime::isValidUserDictName("rime_ice"));
  EXPECT_TRUE(duoime::rime::isValidUserDictName("my-custom.dict_v2"));
  EXPECT_TRUE(duoime::rime::isValidUserDictName("\xE8\x87\xAA\xE5\xAE\x9A\xE4\xB9\x89"));

  // Invalid dict names: empty, traversal, separators, whitespace, control, NUL,
  // .userdb suffix, over-length, and malformed UTF-8.
  EXPECT_FALSE(duoime::rime::isValidUserDictName(""));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("."));
  EXPECT_FALSE(duoime::rime::isValidUserDictName(".."));
  EXPECT_FALSE(duoime::rime::isValidUserDictName(".hidden"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("a..b"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("../escape"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("sub/dict"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("sub\\dict"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("C:dict"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("my dict"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("dict\tname"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("dict\nname"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("dict*"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("duoime_pinyin.userdb"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("duoime_pinyin.USERDB"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName("duoime_pinyin.userdb.txt"));
  EXPECT_FALSE(duoime::rime::isValidUserDictName(std::string("a\0b", 3)));
  EXPECT_FALSE(duoime::rime::isValidUserDictName(
      std::string(duoime::rime::kMaxUserDictNameBytes + 1, 'a')));

  // Malformed UTF-8 sequences must fail.
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\x80", 1)));
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\xC0\xAF", 2)));
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\xE0\x80\xAF", 3)));
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\xED\xA0\x80", 3)));
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\xF4\x90\x80\x80", 4)));
  EXPECT_FALSE(duoime::rime::isValidUtf8NoNul(std::string("\xE4\xBD", 2)));
  EXPECT_FALSE(duoime::rime::isValidUserDictName(std::string("bad\xFF", 4)));
}

void testFilePathSyntaxValidation() {
  EXPECT_TRUE(duoime::rime::isValidImportFilePathSyntax("/tmp/user dict.txt"));
  EXPECT_TRUE(duoime::rime::isValidImportFilePathSyntax(
      "/data/user/0/app/\xE8\xAF\x8D\xE5\xBA\x93.txt"));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax(""));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax(std::string("/tmp/a\0b", 8)));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax("/tmp/bad\npath.txt"));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax("/tmp/bad\rpath.txt"));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax(
      std::string(duoime::rime::kMaxImportFilePathBytes + 1, 'x')));
  EXPECT_FALSE(duoime::rime::isValidImportFilePathSyntax(
      std::string("/tmp/\xED\xA0\x80.txt", 12)));
}

void testExecuteUserDictImportLifecycleAndErrors() {
  TempDirGuard tmp("duoime_user_dict_import_test");
  const auto valid_file = tmp.dir / "entries.txt";
  {
    std::ofstream fout(valid_file, std::ios::binary);
    fout << "\xE4\xBD\xA0\xE5\xA5\xBD\tni hao\t5\n";
  }
  const std::string valid_path = valid_file.string();
  const std::string missing_path = (tmp.dir / "does_not_exist.txt").string();
  const std::string dir_path = tmp.dir.string();

  int invoke_count = 0;
  auto success_fn = [&](const std::string& dict,
                        const std::string& path) -> duoime::rime::NativeImportOutcome {
    ++invoke_count;
    EXPECT_EQ(dict, "duoime_pinyin");
    EXPECT_EQ(path, valid_path);
    return {true, 7};
  };

  // Invalid args rejected before initialization/session/filesystem checks.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                false, true, "../bad", valid_path, success_fn),
            duoime::rime::kImportErrInvalidArgs);
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", "", success_fn),
            duoime::rime::kImportErrInvalidArgs);
  EXPECT_EQ(invoke_count, 0);

  // Uninitialized runtime rejected.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                false, false, "duoime_pinyin", valid_path, success_fn),
            duoime::rime::kImportErrNotInitialized);
  EXPECT_EQ(invoke_count, 0);

  // Active sessions rejected (prevents LevelDB LOCK contention).
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, true, "duoime_pinyin", valid_path, success_fn),
            duoime::rime::kImportErrActiveSessions);
  EXPECT_EQ(invoke_count, 0);

  // Missing file or directory rejected BEFORE invoking librime TsvReader.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", missing_path, success_fn),
            duoime::rime::kImportErrFileNotReadable);
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", dir_path, success_fn),
            duoime::rime::kImportErrFileNotReadable);
  EXPECT_EQ(invoke_count, 0);

  // Unavailable levers API returns kImportErrApiUnavailable.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", valid_path,
                [](const std::string&, const std::string&) {
                  return duoime::rime::NativeImportOutcome{false, -1};
                }),
            duoime::rime::kImportErrApiUnavailable);

  // Native failure (< 0) or C++ exception returns kImportErrNativeFailed.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", valid_path,
                [](const std::string&, const std::string&) {
                  return duoime::rime::NativeImportOutcome{true, -1};
                }),
            duoime::rime::kImportErrNativeFailed);
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", valid_path,
                [](const std::string&, const std::string&) -> duoime::rime::NativeImportOutcome {
                  throw std::runtime_error("simulated native error");
                }),
            duoime::rime::kImportErrNativeFailed);

  // Zero-entry valid import returns 0 cleanly.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", valid_path,
                [](const std::string&, const std::string&) {
                  return duoime::rime::NativeImportOutcome{true, 0};
                }),
            0);

  // Positive-entry import invokes native callback once and returns exact count.
  EXPECT_EQ(duoime::rime::executeUserDictImport(
                true, false, "duoime_pinyin", valid_path, success_fn),
            7);
  EXPECT_EQ(invoke_count, 1);
}

}  // namespace

int main() {
  testStrictUtf16Decoding();
  testUtf8AndDictNameValidation();
  testFilePathSyntaxValidation();
  testExecuteUserDictImportLifecycleAndErrors();
  if (g_failures != 0) {
    std::cerr << g_failures << " UserDictImport test assertion(s) failed.\n";
    return EXIT_FAILURE;
  }
  std::cout << "UserDictImport C++17 unit tests passed (4 test suites).\n";
  return EXIT_SUCCESS;
}
