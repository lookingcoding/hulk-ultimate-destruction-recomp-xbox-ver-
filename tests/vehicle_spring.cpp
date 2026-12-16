#include <cmath>
#include <initializer_list>
#include "common/vehicle_spring.h"

int main() {
    const float offsetX = 0.0f, offsetY = 0.6f, offsetZ = -0.2f;

    // Level body: no pitch/roll bias, so grounded and airborne behavior is unchanged.
    const float level = hulk::VehicleSpringTiltedOffsetErrorY(0.0f, 1.0f, 0.0f, offsetX, offsetY, offsetZ);
    if (level != 0.0f) return 1;

    // Pure pitch about local X: x-axis stays horizontal (m1 = 0), y-axis has m5 = cos(pitch),
    // and z-axis has m9 = -sin(pitch) in this engine's column layout.
    for (float pitch : {0.08f, 0.15f, 0.22f}) {
        const float c = std::cos(pitch), s = std::sin(pitch);
        const float bias = hulk::VehicleSpringTiltedOffsetErrorY(0.0f, c, -s, offsetX, offsetY, offsetZ);
        const float expected = (c - 1.0f) * offsetY + (-s) * offsetZ;
        if (std::fabs(bias - expected) > 1e-6f) return 2;
        if (bias <= 0.0f) return 3;

        // Small tilts slow the descent. Larger tilts reverse it at the in-air clamp.
        const float oldY = 2.0f;
        const float vdt = -1.0f * (1.0f / 60.0f);
        const float uncorrected = oldY + bias + vdt;
        if ((uncorrected > oldY) != (pitch >= 0.15f)) return 4;
        if (std::fabs((uncorrected - bias) - (oldY + vdt)) > 1e-6f) return 5;
    }

    // Roll in the other direction must produce the opposite bias sign.
    const float bias = hulk::VehicleSpringTiltedOffsetErrorY(-0.1f, std::sqrt(0.99f), 0, 0.4f, offsetY, 0);
    if (bias >= 0 || std::fabs(bias - (-0.04f + (std::sqrt(0.99f) - 1) * offsetY)) > 1e-6f) return 6;
    return 0;
}
