#include "kernel/kernel.h"
#include "xdk/hle.h"

namespace {

#ifdef HULK_USA
#define HULK_SET_CURRENT_ROOM sub_002036E0
#define HULK_SET_CURRENT_ROOM_ORIGINAL __imp__sub_002036E0
constexpr uint32_t kQueueTemporaryRoom = 0x00203780;
constexpr uint32_t kLoadTemporaryRooms = 0x00207BA0;
constexpr uint32_t kReleaseTemporaryRooms = 0x00207D80;
#else
#define HULK_SET_CURRENT_ROOM sub_00204130
#define HULK_SET_CURRENT_ROOM_ORIGINAL __imp__sub_00204130
constexpr uint32_t kQueueTemporaryRoom = 0x002041D0;
constexpr uint32_t kLoadTemporaryRooms = 0x00208610;
constexpr uint32_t kReleaseTemporaryRooms = 0x00208800;
#endif

constexpr uint32_t kGraveyardRoom = 571;
constexpr uint32_t kVaultRoom = 572;
constexpr uint32_t kRoomStatus = 0x5A4;
constexpr uint32_t kTemporaryRoomCount = 0xA4C;
constexpr uint32_t kFirstTemporaryRoom = 0xA50;
constexpr uint32_t kTemporaryRoomsActive = 0xAF5;

struct TemporaryRoom {
    uint32_t manager;
    uint32_t room;
};
thread_local TemporaryRoom owned{};

}  // namespace

X86_EXTERN_FUNC(HULK_SET_CURRENT_ROOM_ORIGINAL);
X86_FUNC(HULK_SET_CURRENT_ROOM) {
    const uint32_t manager = ctx.ecx;
    const uint32_t room = kernel::R32(ctx.esp + 4);
    HULK_SET_CURRENT_ROOM_ORIGINAL(ctx, base);

    const uint8_t* fields = base + manager;
    if (owned.manager && manager == owned.manager && room != owned.room) {
        const auto previous = owned.room;
        owned = {};
        if (fields[kTemporaryRoomsActive] && kernel::R32(manager + kTemporaryRoomCount) == 1 &&
            kernel::R32(manager + kFirstTemporaryRoom) == previous) {
            kernel::CallGuest(ctx, kReleaseTemporaryRooms, {});
        }
    }

    // The graveyard intro and c04m02's closing vault scene select a room without
    // streaming its scenery. Check the ID before indexing, as -1 ends a scene.
    if (room != kGraveyardRoom && room != kVaultRoom) return;
    if ((owned.manager && owned.manager != manager) || fields[kTemporaryRoomsActive] ||
        kernel::R32(manager + kTemporaryRoomCount) != 0 || fields[kRoomStatus + room]) return;

    kernel::CallGuest(ctx, kQueueTemporaryRoom, {room});
    kernel::CallGuest(ctx, kLoadTemporaryRooms, {});
    owned = {manager, room};
}
