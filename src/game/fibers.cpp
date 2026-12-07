// XDK 5849 fibers in the European XBE: CreateFiber 00350E1E, SwitchToFiber
// 00350EBD, DeleteFiber 00350EAA, ConvertThreadToFiber 00350F03 (addresses.h has both releases).
// Switching the guest ESP alone cannot suspend the recompiled C++ call stack.
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#else
#if defined(__ANDROID__) && defined(__aarch64__)
// Bionic has no makecontext/swapcontext, so Android arm64 runs the small context switch below instead.
#define HULK_FIBER_ARM64 1
#else
#include <ucontext.h>
#endif
#include <vector>
#endif
#include <cstdint>
#include <cstring>
#include <memory>
#include <unordered_map>
#include "common/addresses.h"
#include "xdk/hle.h"

using namespace kernel;
namespace {
constexpr uint32_t kSwitch = hulk::addr::kSwitchToFiber;
constexpr uint32_t kBootstrap = hulk::addr::kFiberBootstrap;
struct Fiber {
#ifdef _WIN32
    void* native = nullptr;
#elif defined(HULK_FIBER_ARM64)
    void* sp = nullptr;  // callee-saved frame on top of stack
    std::vector<uint8_t> stack;
#else
    ucontext_t uctx{};
    std::vector<uint8_t> stack;
#endif
    X86Context* context = nullptr;
    uint8_t* base = nullptr;
    uint32_t entry = 0;
};
// The guest TLS and every native fiber here belong to one kernel thread.
thread_local std::unordered_map<uint32_t, std::unique_ptr<Fiber>> fibers;
#ifndef _WIN32
thread_local Fiber* g_active_fiber = nullptr;
thread_local Fiber* g_starting_fiber = nullptr;

#if defined(HULK_FIBER_ARM64)
// What a switch has to keep for a suspended fiber: the callee-saved integer set (x19-x28, fp, lr), the floating
// point control register (the guest can change rounding and flush-to-zero) and d8-d15. Everything else a normal
// call may clobber. 96 + 8 + 64 bytes, padded to keep the stack 16-byte aligned.
constexpr size_t kSwitchFrame = 176;

// Saves that set on the leaving fiber's stack, publishes its stack pointer through x0, then resumes the frame x1
// points at: the restored x30 is where it returns to. Arguments are x0/x1 by AAPCS64.
__attribute__((naked)) void HulkFiberSwitch(void**, void*) {
    __asm__ volatile(
        "stp x19, x20, [sp, #-176]!\n\t"
        "stp x21, x22, [sp, #16]\n\t"
        "stp x23, x24, [sp, #32]\n\t"
        "stp x25, x26, [sp, #48]\n\t"
        "stp x27, x28, [sp, #64]\n\t"
        "stp x29, x30, [sp, #80]\n\t"
        "mrs x2, fpcr\n\t"
        "str x2, [sp, #96]\n\t"
        "stp d8, d9, [sp, #104]\n\t"
        "stp d10, d11, [sp, #120]\n\t"
        "stp d12, d13, [sp, #136]\n\t"
        "stp d14, d15, [sp, #152]\n\t"
        "mov x2, sp\n\t"
        "str x2, [x0]\n\t"
        "mov sp, x1\n\t"
        "ldp d14, d15, [sp, #152]\n\t"
        "ldp d12, d13, [sp, #136]\n\t"
        "ldp d10, d11, [sp, #120]\n\t"
        "ldp d8, d9, [sp, #104]\n\t"
        "ldr x2, [sp, #96]\n\t"
        "msr fpcr, x2\n\t"
        "ldp x29, x30, [sp, #80]\n\t"
        "ldp x27, x28, [sp, #64]\n\t"
        "ldp x25, x26, [sp, #48]\n\t"
        "ldp x23, x24, [sp, #32]\n\t"
        "ldp x21, x22, [sp, #16]\n\t"
        "ldp x19, x20, [sp], #176\n\t"
        "ret\n\t");
}

void StartFiberArm64();

// A new fiber starts with an all-zero frame whose saved x30 is the entry point below, so the first switch into it
// returns there on its own stack.
void InitFiberArm64(Fiber& fiber) {
    fiber.stack.resize(1024 * 1024);
    const auto top = reinterpret_cast<uintptr_t>(fiber.stack.data() + fiber.stack.size());
    auto* sp = reinterpret_cast<uint8_t*>((top - kSwitchFrame) & ~uintptr_t(15));
    std::memset(sp, 0, kSwitchFrame);
    auto* frame = reinterpret_cast<uint64_t*>(sp);
    uint64_t fpcr = 0;
    __asm__ volatile("mrs %0, fpcr" : "=r"(fpcr));
    frame[11] = reinterpret_cast<uint64_t>(&StartFiberArm64);  // x30
    frame[12] = fpcr;
    fiber.sp = sp;
}

// Entered by the switch's ret, on the new fiber's own stack: it never returns.
void StartFiberArm64() {
    Fiber& fiber = *g_starting_fiber;
    x86_icall(*fiber.context, fiber.base, fiber.entry);
    x86_trap(*fiber.context, kSwitch, "Xbox fiber entry returned unexpectedly");
}
#else
void StartFiberPosix() {
    Fiber& fiber = *g_starting_fiber;
    x86_icall(*fiber.context, fiber.base, fiber.entry);
    x86_trap(*fiber.context, kSwitch, "Xbox fiber entry returned unexpectedly");
}
#endif
#else
void WINAPI StartFiber(void* parameter) {
    auto& fiber = *static_cast<Fiber*>(parameter);
    x86_icall(*fiber.context, fiber.base, fiber.entry);
    x86_trap(*fiber.context, kSwitch, "Xbox fiber entry returned unexpectedly");
}
#endif
}

X86_FUNC(HULK_SUB_SWITCH_TO_FIBER) {
    const uint32_t next = R32(ctx.esp + 4);
    const uint32_t stackBase = R32(ctx.fs_base + 4);
    const uint32_t tlsIndex = R32(hulk::addr::kFiberTlsIndex);
    const uint32_t tls = R32(stackBase + tlsIndex * 4);
    const uint32_t current = R32(tls + 0x10);
    if (!next || !current) x86_trap(ctx, kSwitch, "invalid Xbox fiber record");

    if (!fibers.count(current)) {
        auto root = std::make_unique<Fiber>();
#ifdef _WIN32
        root->native = IsThreadAFiber() ? GetCurrentFiber() : ConvertThreadToFiberEx(nullptr, FIBER_FLAG_FLOAT_SWITCH);
        if (!root->native) x86_trap(ctx, kSwitch, "could not convert host thread to fiber");
#else
#if defined(HULK_FIBER_ARM64)
        // the first switch away saves this thread's frame, so there is nothing to capture here
        g_active_fiber = root.get();
#else
        if (getcontext(&root->uctx) != 0) x86_trap(ctx, kSwitch, "could not capture host thread context");
        g_active_fiber = root.get();
#endif
#endif
        root->context = &ctx;
        root->base = base;
        fibers.emplace(current, std::move(root));
    }

    // Reproduce the guest save/restore sequence, including the SEH chain and
    // stdcall ret 4. The native switch below preserves the C++ continuation.
    ctx.eax = next;
    ctx.edx = tls;
    ctx.ecx = current;
    X86_PUSH32(ctx.ebp);
    X86_PUSH32(ctx.esi);
    X86_PUSH32(ctx.edi);
    X86_PUSH32(ctx.ebx);
    X86_PUSH32(R32(ctx.fs_base));
    W32(current + 0x0C, ctx.esp);
    ctx.esp = R32(next + 0x0C);
    W32(tls + 0x10, next);
    W32(ctx.fs_base, R32(ctx.esp)); ctx.esp += 4;
    ctx.ebx = R32(ctx.esp); ctx.esp += 4;
    ctx.edi = R32(ctx.esp); ctx.esp += 4;
    ctx.esi = R32(ctx.esp); ctx.esp += 4;
    ctx.ebp = R32(ctx.esp); ctx.esp += 4;
    const uint32_t entry = R32(ctx.esp);
    ctx.esp += 8;
    if (next == current) return;

    if (!fibers.count(next)) {
        // A new fiber starts at the XDK bootstrap. A different continuation
        // here would require a missing/migrated native stack; fail explicitly.
        if (entry != kBootstrap) x86_trap(ctx, kSwitch, "unknown resumed or migrated Xbox fiber");
        auto fiber = std::make_unique<Fiber>();
        fiber->context = &ctx;
        fiber->base = base;
        fiber->entry = entry;
#ifdef _WIN32
        fiber->native = CreateFiberEx(64 * 1024, 64 * 1024 * 1024, FIBER_FLAG_FLOAT_SWITCH, StartFiber, fiber.get());
        if (!fiber->native) x86_trap(ctx, kSwitch, "could not allocate host fiber");
#else
#if defined(HULK_FIBER_ARM64)
        InitFiberArm64(*fiber);
#else
        if (getcontext(&fiber->uctx) != 0) x86_trap(ctx, kSwitch, "could not initialize POSIX fiber context");
        fiber->stack.resize(1024 * 1024);
        fiber->uctx.uc_stack.ss_sp = fiber->stack.data();
        fiber->uctx.uc_stack.ss_size = fiber->stack.size();
        fiber->uctx.uc_link = nullptr;
        makecontext(&fiber->uctx, StartFiberPosix, 0);
#endif
#endif
        LOGI("fiber: created native stack for guest %08X", next);
        fibers.emplace(next, std::move(fiber));
    }
#ifdef _WIN32
    SwitchToFiber(fibers.at(next)->native);
#else
    Fiber* prev = g_active_fiber ? g_active_fiber : fibers.at(current).get();
    Fiber* dst = fibers.at(next).get();
    g_active_fiber = dst;
    g_starting_fiber = dst;
#if defined(HULK_FIBER_ARM64)
    HulkFiberSwitch(&prev->sp, dst->sp);
#else
    swapcontext(&prev->uctx, &dst->uctx);
#endif
#endif
}

X86_EXTERN_FUNC(HULK_IMP(HULK_SUB_DELETE_FIBER));
X86_FUNC(HULK_SUB_DELETE_FIBER) {
    const uint32_t guest = R32(ctx.esp + 4);
    if (auto it = fibers.find(guest); it != fibers.end()) {
#ifdef _WIN32
        if (it->second->native == GetCurrentFiber()) x86_trap(ctx, hulk::addr::kDeleteFiber, "deleting the active Xbox fiber");
        DeleteFiber(it->second->native);
#else
        if (it->second.get() == g_active_fiber) x86_trap(ctx, hulk::addr::kDeleteFiber, "deleting the active Xbox fiber");
#endif
        fibers.erase(it);
    }
    HULK_IMP(HULK_SUB_DELETE_FIBER)(ctx, base);
}
