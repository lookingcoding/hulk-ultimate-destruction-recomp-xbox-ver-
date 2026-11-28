#pragma once
#include <cstdint>

// What the host code finds in default.xbe by hand. The European release (title 56550039, entry 0020AAC6, the
// HulkRecompiled target) is the default; HULK_USA builds HulkRecompiledUSA for the North American release (USA, Asia;
// entry 0020A016). That build is the same code at other addresses: each USA value is where the European code around
// it matches with the addresses in it masked out, data read from the matching instruction, vtables and type
// descriptors from RTTI. The structures the code uses (FE screens, widgets, functors, fibers) are laid out alike.
namespace hulk::addr {
#ifdef HULK_USA
inline constexpr uint32_t kGuestNew = 0x0008D690;             // operator new, cdecl
inline constexpr uint32_t kRegisterCallback = 0x000FC1E0;     // cdecl (name, functor): a function the scripts call
inline constexpr uint32_t kRegisterIntCallback = 0x000FC200;  // cdecl (name, functor): a named value's int callback
inline constexpr uint32_t kFindWidget = 0x000FC260;           // cdecl (name): the widget of the current screen
inline constexpr uint32_t kDynamicCast = 0x00344E74;          // __RTDynamicCast
inline constexpr uint32_t kFunctorVtable = 0x00409070;        // functor: method (thiscall owner, argc, argv)
inline constexpr uint32_t kIntFunctorVtable = 0x00409080;     // functor: method (thiscall owner, int value)
inline constexpr uint32_t kSharedHandler = 0x000BBD10;        // AudioQualityChanged
inline constexpr uint32_t kSyncHandler = 0x000B45E0;          // Print
inline constexpr uint32_t kWidgetType = 0x0049DBA4;           // FEObject type descriptor
inline constexpr uint32_t kTextSelectorType = 0x0049DBBC;     // TextSelector type descriptor
inline constexpr uint32_t kHSliderVtable = 0x0040C48C;
inline constexpr uint32_t kTextSelectorVtable = 0x0040C4E4;
inline constexpr uint32_t kFrontend = 0x004E0A60;             // the FE manager
inline constexpr uint32_t kStartMission = 0x000BC5C0;         // thiscall (mode, id, 1, 1): starts a mission
inline constexpr uint32_t kApp = 0x004DD700;                  // the app, its flow manager at +0x54
inline constexpr uint32_t kAppFlow = 0x54;                    // the app's flow manager
inline constexpr uint32_t kAppFlowMissions = 0x20;            // its story-mode manager: mission ids at +0x26C, levels at +0x6C
inline constexpr uint32_t kCameraInvertX = 0x004DD83A, kCameraInvertY = 0x004DD83B;
inline constexpr uint32_t kFiberTlsIndex = 0x004E5A9C;
inline constexpr uint32_t kSwitchToFiber = 0x0035551D, kDeleteFiber = 0x0035550A, kFiberBootstrap = 0x00355439;
inline constexpr uint32_t kHintBegin = 0x000CE700;            // hud_triggerButtonHintBegin
#define HULK_SUB_FE_CALLBACKS sub_000C43A0  // the frontend's callbacks object
#define HULK_SUB_FE_SCREEN_CREATE sub_000E6620
#define HULK_SUB_FE_SCREEN_FIND sub_000E6BE0
#define HULK_SUB_FE_SCREEN_FIND_ALT sub_000E6490
#define HULK_SUB_FE_CLEAR sub_000EFAF0
#define HULK_SUB_FE_DESTROY sub_000DDFC0
#define HULK_SUB_FE_INITIALISE sub_000E8310
// cheats (game/cheat_stats.cpp): IsUnlockableOn's gameplay call sites by return address, the damage a character takes,
// its health setter (thiscall value, force) and the world clock's scale setter (thiscall float)
#define HULK_SUB_IS_UNLOCKABLE_ON sub_00092940
#define HULK_SUB_APPLY_DAMAGE sub_00043350
inline constexpr uint32_t kRetInvulnerability = 0x000434FF, kRetDoubleDamage = 0x000434B1;
inline constexpr uint32_t kRetDoubleDamageProps = 0x001D709B, kRetRegenerator = 0x00040BC1;
inline constexpr uint32_t kRetLowGravityCharacter = 0x000826CA, kRetLowGravityWorld = 0x001B5DE4;
inline constexpr uint32_t kRetLowGravityWorldOff = 0x001B5E53;
inline constexpr uint32_t kSetHealth = 0x0003B1C0, kTimerSetScale = 0x00086100;
inline constexpr uint32_t kPhysicsWorld = 0x00554C10;  // its gravity's y at +0x14 (low gravity: -500, else -3000)
#define HULK_SUB_AUDIO_QUALITY sub_000BBD10
#define HULK_SUB_PRINT sub_000B45E0
#define HULK_SUB_MENU_PROMPT sub_000BC900   // the frontend's bottom prompt
#define HULK_SUB_SWITCH_TO_FIBER sub_0035551D
#define HULK_SUB_DELETE_FIBER sub_0035550A
#define HULK_SUB_CAMERA_INVERT_X sub_000BBD80  // CameraInvertXChanged
#define HULK_SUB_CAMERA_INVERT_Y sub_000BBDA0  // CameraInvertYChanged
#define HULK_SUB_NATIVE_TEXT_DRAW sub_000F7D60
#define HULK_SUB_FE_TEXT_LAYOUT sub_000F83F0
#define HULK_SUB_FE_TEXT_DESTROY sub_000F7960
#define HULK_SUB_HINT_BEGIN sub_000CE700       // hud_triggerButtonHintBegin
inline constexpr uint32_t kFrameSwapVBlanks = 0x0055549C;     // vertical blanks since the last swap
inline constexpr uint32_t kFrameSwapOneVBlank = 0x005554A0;   // byte: wait for one blank, not two (loading)
inline constexpr uint32_t kSetTexCoordIndex = 0x00385D40;     // D3DDevice_SetTextureState_TexCoordIndex
inline constexpr uint32_t kTextureStates = 0x0039DB10;        // D3D_DeferredTextureState, [4][32]
#define HULK_SUB_POST_EFFECT sub_00325110      // thiscall: the bloom pass over the finished scene
#define HULK_SUB_FRAME_SWAP sub_0031B190       // thiscall: waits for the blanks, then D3DDevice_Swap
#define HULK_SUB_GUARDED_CALL_A sub_002152F0   // the guarded call whose resume point is 0x215318
#define HULK_SUB_GUARDED_CALL_B sub_002D6F10   // the guarded call whose resume point is 0x2D6F32
inline constexpr uint32_t kRenderManager = 0x004E231C;        // the render manager, made on first use (0x1C3D90)
#define HULK_SUB_RENDER_FRAME sub_001BC720     // the render manager's frame (tail jump to 0x1C3E10)
#define HULK_SUB_SET_VIEW sub_001C1F30         // thiscall render layer (transform, fov, aspect, near, far)
#define HULK_SUB_APPLY_FOG sub_001C2210        // thiscall render layer: the frame's fog and clear colour
#define HULK_SUB_GET_LANGUAGE sub_00209F50     // XGetLanguage: the console's language (language.h)
#define HULK_SUB_CHASE_CAM_UPDATE sub_000A75D0  // thiscall chase camera, its update (vtable +0x20; ret 0x10)
// the game's own Lua 5.1 (common/lua_bridge.cpp, docs/lua-mods.md): the ScriptHandler singleton, which owns one
// lua_State at +0x08, and the C API the bridge calls. Source: D:\Projects\Build Cache\hulk-issue23\lua-research\
// addresses.md (static analysis of this XBE; the numbers have not been proven in game yet).
inline constexpr uint32_t kScriptHandler = 0x004E23CC;      // ScriptHandler::Get's singleton, 0 before it exists
inline constexpr uint32_t kScriptHandlerState = 0x08;       // the lua_State* inside it
inline constexpr uint32_t kLuaLoadBuffer = 0x00339A60;      // int luaL_loadbuffer(L, chunk, len, name)
inline constexpr uint32_t kLuaPcall = 0x002139F0;           // int lua_pcall(L, nargs, nresults, handler)
inline constexpr uint32_t kLuaGetTop = 0x00212D70;          // int lua_gettop(L)
inline constexpr uint32_t kLuaSetTop = 0x00212ED0;          // void lua_settop(L, index)
inline constexpr uint32_t kLuaToString = 0x00213190;        // const char* lua_tostring(L, index)
inline constexpr uint32_t kLuaToNumber = 0x002130E0;        // lua_Number lua_tonumber(L, index) in x87 st(0)
inline constexpr uint32_t kLuaGetField = 0x00213600;        // void lua_getfield(L, index, key)
inline constexpr uint32_t kLuaPushNumber = 0x00213340;      // void lua_pushnumber(L, lua_Number n)
#else
inline constexpr uint32_t kGuestNew = 0x0008D730;
inline constexpr uint32_t kRegisterCallback = 0x000FC400;
inline constexpr uint32_t kRegisterIntCallback = 0x000FC420;
inline constexpr uint32_t kFindWidget = 0x000FC480;
inline constexpr uint32_t kDynamicCast = 0x00340764;
inline constexpr uint32_t kFunctorVtable = 0x00409B30;
inline constexpr uint32_t kIntFunctorVtable = 0x00409B40;
inline constexpr uint32_t kSharedHandler = 0x000BBEC0;
inline constexpr uint32_t kSyncHandler = 0x000B46B0;
inline constexpr uint32_t kWidgetType = 0x0049FCE4;
inline constexpr uint32_t kTextSelectorType = 0x0049FCFC;
inline constexpr uint32_t kHSliderVtable = 0x0040CF54;
inline constexpr uint32_t kTextSelectorVtable = 0x0040CFAC;
inline constexpr uint32_t kFrontend = 0x004E2BA0;
inline constexpr uint32_t kStartMission = 0x000BC770;         // thiscall (mode, id, 1, 1): starts a mission
inline constexpr uint32_t kApp = 0x004DF840;
inline constexpr uint32_t kAppFlow = 0x54;                    // the app's flow manager
inline constexpr uint32_t kAppFlowMissions = 0x20;            // its story-mode manager: mission ids at +0x26C, levels at +0x6C
inline constexpr uint32_t kCameraInvertX = 0x004DF97A, kCameraInvertY = 0x004DF97B;
inline constexpr uint32_t kFiberTlsIndex = 0x004E7BDC;
inline constexpr uint32_t kSwitchToFiber = 0x00350EBD, kDeleteFiber = 0x00350EAA, kFiberBootstrap = 0x00350DD9;
inline constexpr uint32_t kHintBegin = 0x000CE870;            // hud_triggerButtonHintBegin
#define HULK_SUB_FE_CALLBACKS sub_000C4500
#define HULK_SUB_FE_SCREEN_CREATE sub_000E6840
#define HULK_SUB_FE_SCREEN_FIND sub_000E6E00
#define HULK_SUB_FE_SCREEN_FIND_ALT sub_000E66B0
#define HULK_SUB_FE_CLEAR sub_000EFD10
#define HULK_SUB_FE_DESTROY sub_000DE1E0
#define HULK_SUB_FE_INITIALISE sub_000E8530
#define HULK_SUB_IS_UNLOCKABLE_ON sub_000929E0
#define HULK_SUB_APPLY_DAMAGE sub_00043330
inline constexpr uint32_t kRetInvulnerability = 0x000434DF, kRetDoubleDamage = 0x00043491;
inline constexpr uint32_t kRetDoubleDamageProps = 0x001D7ABB, kRetRegenerator = 0x00040BA1;
inline constexpr uint32_t kRetLowGravityCharacter = 0x000826AA, kRetLowGravityWorld = 0x001B6024;
inline constexpr uint32_t kRetLowGravityWorldOff = 0x001B6093;
inline constexpr uint32_t kSetHealth = 0x0003B190, kTimerSetScale = 0x000860E0;
inline constexpr uint32_t kPhysicsWorld = 0x004F8720;
#define HULK_SUB_AUDIO_QUALITY sub_000BBEC0
#define HULK_SUB_PRINT sub_000B46B0
#define HULK_SUB_MENU_PROMPT sub_000BCA60
#define HULK_SUB_SWITCH_TO_FIBER sub_00350EBD
#define HULK_SUB_DELETE_FIBER sub_00350EAA
#define HULK_SUB_CAMERA_INVERT_X sub_000BBF30
#define HULK_SUB_CAMERA_INVERT_Y sub_000BBF50
#define HULK_SUB_NATIVE_TEXT_DRAW sub_000F7F80
#define HULK_SUB_FE_TEXT_LAYOUT sub_000F8610
#define HULK_SUB_FE_TEXT_DESTROY sub_000F7B80
#define HULK_SUB_HINT_BEGIN sub_000CE870       // hud_triggerButtonHintBegin
inline constexpr uint32_t kFrameSwapVBlanks = 0x004F8020;
inline constexpr uint32_t kFrameSwapOneVBlank = 0x004F8024;
inline constexpr uint32_t kSetTexCoordIndex = 0x00386800;
inline constexpr uint32_t kTextureStates = 0x0039E5D0;
#define HULK_SUB_POST_EFFECT sub_00226720
#define HULK_SUB_FRAME_SWAP sub_0021F300
#define HULK_SUB_GUARDED_CALL_A sub_0032DC20   // the guarded call whose resume point is 0x32DC48
#define HULK_SUB_GUARDED_CALL_B sub_002B9850   // the guarded call whose resume point is 0x2B9872
inline constexpr uint32_t kRenderManager = 0x004E445C;
#define HULK_SUB_RENDER_FRAME sub_001BD100
#define HULK_SUB_SET_VIEW sub_001C2940
#define HULK_SUB_APPLY_FOG sub_001C2C20
#define HULK_SUB_GET_LANGUAGE sub_0020AA00
#define HULK_SUB_CHASE_CAM_UPDATE sub_000A76A0
// the game's own Lua 5.1 (common/lua_bridge.cpp, docs/lua-mods.md): the ScriptHandler singleton, which owns one
// lua_State at +0x08, and the C API the bridge calls. Source: D:\Projects\Build Cache\hulk-issue23\lua-research\
// addresses.md (static analysis of this XBE; the numbers have not been proven in game yet).
inline constexpr uint32_t kScriptHandler = 0x004E450C;      // ScriptHandler::Get's singleton, 0 before it exists
inline constexpr uint32_t kScriptHandlerState = 0x08;       // the lua_State* inside it
inline constexpr uint32_t kLuaLoadBuffer = 0x00214330;      // int luaL_loadbuffer(L, chunk, len, name)
inline constexpr uint32_t kLuaPcall = 0x0032C320;           // int lua_pcall(L, nargs, nresults, handler)
inline constexpr uint32_t kLuaGetTop = 0x0032B6A0;          // int lua_gettop(L)
inline constexpr uint32_t kLuaSetTop = 0x0032B800;          // void lua_settop(L, index)
inline constexpr uint32_t kLuaToString = 0x0032BAC0;        // const char* lua_tostring(L, index)
inline constexpr uint32_t kLuaToNumber = 0x0032BA10;        // lua_Number lua_tonumber(L, index) in x87 st(0)
inline constexpr uint32_t kLuaGetField = 0x0032BF30;        // void lua_getfield(L, index, key)
inline constexpr uint32_t kLuaPushNumber = 0x0032BC70;      // void lua_pushnumber(L, lua_Number n)
#endif
}  // namespace hulk::addr

// a hooked function's original, __imp__ and its name
#define HULK_IMP(f) HULK_IMP_(f)
#define HULK_IMP_(f) __imp__##f
