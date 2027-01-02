#pragma once
#include <array>
#include <cmath>
#include <cstdint>

namespace hulk {
using CameraPose = std::array<float, 16>;

// Sample only once per world tick. Repeated renders advance the fraction, never the history.
struct RenderCamera {
    uint32_t manager = 0;
    CameraPose previous{}, current{};
    float fraction = 0;
    bool ready = false;

    void Sample(uint32_t id, const CameraPose& pose) {
        ready = id && id == manager;
        manager = id;
        previous = current;
        current = pose;
    }

    bool Blend(CameraPose& out) const {
        if (!ready || !(fraction >= 0 && fraction < 1)) return false;
        // Never pan across a teleport or a hard cut. Pure3D stores translation in row 3.
        float distance2 = 0;
        for (int i = 12; i < 15; ++i) {
            float d = current[i] - previous[i];
            distance2 += d*d;
        }
        if (!(distance2 < 64)) return false;
        out = current;
        for (int row : {0, 4, 8, 12}) {
            float dot = 0;
            for (int i = row; i < row + 3; ++i) {
                dot += previous[i] * current[i];
                out[i] = previous[i] + fraction * (current[i] - previous[i]);
            }
            if (row != 12 && !(dot > .8f && dot < 1.01f)) return false;
        }
        // Re-orthogonalize the blended basis to prevent scaling during turns.
        for (int row : {0, 4, 8}) {
            for (int prior = 0; prior < row; prior += 4) {
                float dot = 0;
                for (int i = 0; i < 3; ++i) dot += out[row+i] * out[prior+i];
                for (int i = 0; i < 3; ++i) out[row+i] -= dot * out[prior+i];
            }
            float len = std::sqrt(out[row]*out[row] + out[row+1]*out[row+1] + out[row+2]*out[row+2]);
            if (!(len > .8f && len < 1.1f)) return false;
            for (int i = 0; i < 3; ++i) out[row+i] /= len;
        }
        return true;
    }
};
inline RenderCamera render_camera;
}
