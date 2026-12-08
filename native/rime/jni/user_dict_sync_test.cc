// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
//
// Pure C++17 unit tests for user_dict_sync.h.

#include "user_dict_sync.h"

#include <cassert>
#include <cstdio>
#include <stdexcept>

int main() {
  using namespace duoime::rime;

  // 1) Rejects when librime is not initialized
  bool invoked = false;
  assert(executeUserDictSync(false, false, [&]() -> NativeSyncOutcome {
           invoked = true;
           return {true, true};
         }) == kSyncErrNotInitialized);
  assert(!invoked);

  // 2) Rejects when live sessions are still open (LevelDB lock safety)
  assert(executeUserDictSync(true, true, [&]() -> NativeSyncOutcome {
           invoked = true;
           return {true, true};
         }) == kSyncErrActiveSessions);
  assert(!invoked);

  // 3) Reports API unavailable cleanly
  assert(executeUserDictSync(true, false, []() -> NativeSyncOutcome {
           return {false, false};
         }) == kSyncErrApiUnavailable);

  // 4) Reports native sync failure cleanly
  assert(executeUserDictSync(true, false, []() -> NativeSyncOutcome {
           return {true, false};
         }) == kSyncErrNativeFailed);

  // 5) Catches unexpected C++ exceptions without crossing JNI boundary
  assert(executeUserDictSync(true, false, []() -> NativeSyncOutcome {
           throw std::runtime_error("boom");
         }) == kSyncErrNativeFailed);

  // 6) Returns kSyncOk when initialized, quiesced, and sync_user_data succeeds
  assert(executeUserDictSync(true, false, [&]() -> NativeSyncOutcome {
           invoked = true;
           return {true, true};
         }) == kSyncOk);
  assert(invoked);

  std::printf("UserDictSync C++17 unit tests passed (6 test cases).\n");
  return 0;
}
