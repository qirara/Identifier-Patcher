// The interceptor's side of the KeyMint hook, as the router sees it.
//
// Both definitions live in keymint_hook.cpp, in the same shared object as the router, so a
// signature that drifted between the two would link cleanly and misbehave at runtime. One header,
// included by both, makes a drift a compile error instead.
#ifndef TEESIM_KEYMINT_HOOK_H
#define TEESIM_KEYMINT_HOOK_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Set by the router around calls into the real HAL so the interceptor lets those transactions
// through instead of looping back to us.
void teesim_hook_set_forwarding(bool forwarding);

// How the RKP gate should treat a caller uid, as the router's live profiles see it.
enum {
  TS_RKP_NOT_TARGET = 0,        // in no profile: never denied
  TS_RKP_KEYBOX_TARGET = 1,     // a patch/generation profile: denied (unless the level is rkp-only)
  TS_RKP_HARDWARE_TARGET = 2,   // a hardware-mode profile: never denied, the real KeyMint attests
};

// Implemented by the router (keymint_router.cpp); called by the hook's RKP gate.
int teesim_rkp_target_kind(int32_t uid);

// What the RKP gate decided for the request this thread is serving.
//
// keystore2 resolves the attest key on the app's own binder thread before calling generateKey, so
// the router prints this on its generateKey line to say whether an attest key it is about to
// forward got past the gate, and which way.
typedef struct {
  // "denied" | "allowed-not-target" | "allowed-hardware-mode" | "allowed-rkp-only-level" | "none".
  const char *verdict;
  int32_t uid;      // the uid the gate saw, or -1
  uint32_t rid;     // the request id the gate's own log line carried, or 0
  uint32_t age_ms;  // how long ago the verdict was recorded, in milliseconds
} TsRkpVerdict;

// Take this thread's verdict, clearing it. Clearing matters: a verdict armed for a request
// keystore2 then abandoned would otherwise be reported on the next app's generateKey. `age_ms` is
// what distinguishes the two — a verdict from milliseconds ago belongs to the request in hand, one
// from seconds ago does not.
void teesim_hook_take_rkp_verdict(TsRkpVerdict *out);

#ifdef __cplusplus
}
#endif

#endif  // TEESIM_KEYMINT_HOOK_H
