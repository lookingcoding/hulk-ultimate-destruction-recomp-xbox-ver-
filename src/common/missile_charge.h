#pragma once
#include <bit>
#include <cstdint>

namespace hulk {
// The missile pack's two-thirds-second track runs out after 40 ticks at 60 Hz.
// Its authored duration (0x3f2aaab0) gives a rate of 1.49999928 and a final
// accumulated charge of 0.999999225. Without the last fraction the fire node
// never starts and the primed missile effect stays behind (#23).
inline bool MissileChargeNeedsRounding(uint32_t tag, float duration, float target, float charge) {
    constexpr float packDuration = std::bit_cast<float>(0x3f2aaab0u);
    return tag == 2 && duration == packDuration && target == 1.0f &&
           charge >= 1.0f - 1e-6f && charge < 1.0f;
}
}  // namespace hulk
