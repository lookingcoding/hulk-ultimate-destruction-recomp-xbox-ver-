#include <bit>
#include <limits>
#include "common/missile_charge.h"

int main() {
    using hulk::MissileChargeNeedsRounding;
    constexpr float duration = std::bit_cast<float>(0x3f2aaab0u);
    constexpr float rate = 1.0f / duration;
    float charge = 0;
    for (int tick = 1; tick <= 40; ++tick) {
        charge += (1.0f / 60.0f) * rate;
        if (MissileChargeNeedsRounding(2, duration, 1, charge) != (tick == 40)) return 1;
    }
    if (charge >= 1.0f) return 2;  // The uncorrected guest misses the fire threshold.
    if (MissileChargeNeedsRounding(1, duration, 1, charge) ||
        MissileChargeNeedsRounding(2, 0.5f, 1, charge) ||
        MissileChargeNeedsRounding(2, duration, 0.5f, charge)) return 3;
    if (MissileChargeNeedsRounding(2, duration, 1, 1.0f) ||
        MissileChargeNeedsRounding(2, duration, 1, 1.01f) ||
        MissileChargeNeedsRounding(2, duration, 1, std::numeric_limits<float>::quiet_NaN())) return 4;
    return 0;
}
