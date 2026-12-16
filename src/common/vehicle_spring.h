#pragma once

namespace hulk {

// Issue #35: a vehicle's four wheel reference points are transformed by the previous body
// matrix, so their average height includes the rotated tread offset:
//   averageY = bodyY + m1*offsetX + m5*offsetY + m9*offsetZ
// (m1, m5 and m9 are the world-Y components of the local X, Y and Z axes).
// The vehicle spring subtracts offsetY unrotated. When pitch or roll is present, that leaves
// this per-update vertical error in the body height:
//   m1*offsetX + (m5 - 1)*offsetY + m9*offsetZ
// On the ground the wheel contact correction cancels it, but in the airborne state it keeps
// lifting the body faster than the in-air spring velocity lets it fall back to the wheels.
inline float VehicleSpringTiltedOffsetErrorY(float m1, float m5, float m9,
                                             float offsetX, float offsetY, float offsetZ) {
    return m1 * offsetX + (m5 - 1.0f) * offsetY + m9 * offsetZ;
}

}  // namespace hulk
