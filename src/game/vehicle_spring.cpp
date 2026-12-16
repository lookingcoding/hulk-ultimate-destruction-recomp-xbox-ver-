// Issue #35: stop a pitched airborne vehicle (the Hard-mode convoy truck) from lifting forever.
//
// The vehicle's 0x18F910 update transforms four wheel reference points through the previous
// body matrix (which includes the rotated treadOffset), then computes body Y as their average
// minus the unrotated treadOffset.y. While wheels touch the ground the contact correction hides
// that missing rotated offset. Once a collision leaves the vehicle pitched in the airborne state
// (actor+0x140 == 3), the pitch term keeps adding upward displacement every update, while the
// in-air spring only lets the wheels descend at inAirMaxSpringVelocity (1.0). The vehicle rises
// away from its wheel contacts and never reaches the ground again.
//
// Restore the rotated offset consistently for airborne updates: subtract the pitch/roll bias
// from the track matrix translation after the original update. Grounded behavior is unchanged.
#include <bit>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include "common/vehicle_spring.h"
#include "core/log.h"
#include "xdk/hle.h"

#ifdef HULK_USA
#define HULK_SUB_VEHICLE_SPRING_UPDATE sub_0018F6D0
#define HULK_IMP_VEHICLE_SPRING_UPDATE __imp__sub_0018F6D0
#define HULK_SUB_SPATIAL_FROM_HANDLE sub_000592A0
#define HULK_IMP_SPATIAL_FROM_HANDLE __imp__sub_000592A0
#else
#define HULK_SUB_VEHICLE_SPRING_UPDATE sub_0018F910
#define HULK_IMP_VEHICLE_SPRING_UPDATE __imp__sub_0018F910
#define HULK_SUB_SPATIAL_FROM_HANDLE sub_00059280
#define HULK_IMP_SPATIAL_FROM_HANDLE __imp__sub_00059280
#endif

namespace {
float FloatAt(uint32_t address, uint8_t* base) {
    return std::bit_cast<float>(uint32_t(X86_MEM32(address)));
}

struct SpringOwner {
    uint32_t handle;
    uint32_t actor;
};
thread_local SpringOwner* resolving = nullptr;
}  // namespace

// 0x59280 resolves the reference held by the vehicle spring and returns its spatial object.
// The spring update calls it with the vehicle's own reference; remember the owner actor only
// for that call so the airborne-state check below does not add any global work.
X86_EXTERN_FUNC(HULK_IMP_SPATIAL_FROM_HANDLE);
X86_FUNC(HULK_SUB_SPATIAL_FROM_HANDLE) {
    const uint32_t handle = ctx.ecx;
    HULK_IMP_SPATIAL_FROM_HANDLE(ctx, base);
    if (resolving && handle == resolving->handle && ctx.eax)
        resolving->actor = X86_MEM32(ctx.eax + 0x10);
}

X86_EXTERN_FUNC(HULK_IMP_VEHICLE_SPRING_UPDATE);
X86_FUNC(HULK_SUB_VEHICLE_SPRING_UPDATE) {
    const uint32_t node = ctx.ecx;
    if (!node || X86_MEM32(ctx.esp + 4) || !X86_MEM32(node + 0x24)) {
        HULK_IMP_VEHICLE_SPRING_UPDATE(ctx, base);
        return;
    }
    const float dt = FloatAt(ctx.esp + 8, base);
    SpringOwner owner{uint32_t(X86_MEM32(node + 0x20)), 0};
    SpringOwner* previous = resolving;
    resolving = &owner;
    HULK_IMP_VEHICLE_SPRING_UPDATE(ctx, base);
    resolving = previous;

    // The short early-return path does not resolve an actor and must not be touched. A
    // tiny dt takes the direct matrix-snapshot path, which has no rotated-offset bias.
    const uint32_t actor = owner.actor;
    if (!actor || X86_MEM32(actor + 0x140) != 3 || !std::isfinite(dt) || std::fabs(dt) <= 1e-5f) return;

    const uint32_t config = X86_MEM32(node + 0x1C);
    const uint32_t track = X86_MEM32(node + 0x24);
    const uint32_t spatial = X86_MEM32(actor + 0x10);
    const uint32_t matrix = spatial ? X86_MEM32(spatial + 0x18) : 0;
    if (!config || !track || !matrix) return;

    const float bias = hulk::VehicleSpringTiltedOffsetErrorY(
        FloatAt(matrix + 0x14, base), FloatAt(matrix + 0x24, base), FloatAt(matrix + 0x34, base),
        FloatAt(config + 0x34, base), FloatAt(config + 0x38, base), FloatAt(config + 0x3C, base));
    if (!std::isfinite(bias) || bias == 0.0f) return;

    const float trackY = FloatAt(track + 0x4C, base);
    if (!std::isfinite(trackY)) return;
    X86_MEM32(track + 0x4C) = std::bit_cast<uint32_t>(trackY - bias);

    static const bool trace = [] {
        const char* value = std::getenv("HULK_TEST_VEHICLE_SPRING");
        return value && *value;
    }();
    if (trace) {
        static thread_local unsigned calls = 0;
        static thread_local double sum = 0;
        static thread_local auto next = std::chrono::steady_clock::now();
        ++calls;
        sum += bias;
        const auto now = std::chrono::steady_clock::now();
        if (now >= next) {
            LOGI("vehicle spring: airborne correction calls=%u avgBias=%.5f trackY=%.4f", calls, sum / calls, trackY - bias);
            calls = 0;
            sum = 0;
            next = now + std::chrono::seconds(1);
        }
    }
}
