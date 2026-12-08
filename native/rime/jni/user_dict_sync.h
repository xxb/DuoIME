// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
//
// Pure C++17 validation and dispatch helpers for standard Rime user-dictionary
// synchronization via librime's RimeApi::sync_user_data.

#ifndef DUOIME_RIME_JNI_USER_DICT_SYNC_H_
#define DUOIME_RIME_JNI_USER_DICT_SYNC_H_

#include <cstdint>

namespace duoime::rime {

// Stable JNI result codes returned by nativeSyncUserData.
// 0 indicates success; negative values indicate structured failures matching
// RimeUserDictSyncCodes on the Kotlin side.
constexpr int32_t kSyncOk = 0;
constexpr int32_t kSyncErrNotInitialized = -2;
constexpr int32_t kSyncErrActiveSessions = -3;
constexpr int32_t kSyncErrApiUnavailable = -5;
constexpr int32_t kSyncErrNativeFailed = -6;

struct NativeSyncOutcome {
  bool api_available = false;
  bool succeeded = false;
};

template <typename NativeSyncFn>
int32_t executeUserDictSync(bool initialized,
                            bool has_active_sessions,
                            NativeSyncFn&& native_sync_fn) {
  if (!initialized) {
    return kSyncErrNotInitialized;
  }
  if (has_active_sessions) {
    return kSyncErrActiveSessions;
  }
  try {
    const NativeSyncOutcome outcome = native_sync_fn();
    if (!outcome.api_available) {
      return kSyncErrApiUnavailable;
    }
    return outcome.succeeded ? kSyncOk : kSyncErrNativeFailed;
  } catch (...) {
    return kSyncErrNativeFailed;
  }
}

}  // namespace duoime::rime

#endif  // DUOIME_RIME_JNI_USER_DICT_SYNC_H_
