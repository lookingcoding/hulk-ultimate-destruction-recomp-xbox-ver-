# The Incredible Hulk: Ultimate Destruction (original Xbox), statically recompiled

cmake_minimum_required(VERSION 3.25)

# -march=x86-64-v2 is an x86-64 ISA level and the presets pass it in the cache variables, so it has to leave the
# flags before project() runs its compiler check: otherwise a cross build for another architecture stops there with
# "unsupported argument 'x86-64-v2'". On x86-64 the level goes back into the cache afterwards, and elsewhere the char
# signedness it stands for is restored instead: ARM defaults to unsigned char, while the recompiled guest code and the
# host code written for it assume the x86 signed one.
set(HULK_X86_ISA)
foreach(flags CMAKE_C_FLAGS CMAKE_CXX_FLAGS)
    string(REGEX MATCH "-march=[^ ]*x86-64[^ ]*" isa "${${flags}}")
    if(isa)
        if(NOT HULK_X86_ISA)
            set(HULK_X86_ISA "${isa}")
        endif()
        string(REGEX REPLACE " ?-march=[^ ]*x86-64[^ ]*" "" cleaned "${${flags}}")
        string(STRIP "${cleaned}" cleaned)
        set(${flags} "${cleaned}" CACHE STRING "" FORCE)
    endif()
endforeach()

project(HulkRecompiled LANGUAGES C CXX)

if(CMAKE_SYSTEM_PROCESSOR MATCHES "^(x86_64|AMD64|amd64)$")
    if(HULK_X86_ISA)
        foreach(flags CMAKE_C_FLAGS CMAKE_CXX_FLAGS)
            if(NOT "${${flags}}" MATCHES "-march=[^ ]*x86-64[^ ]*")
                string(STRIP "${${flags}} ${HULK_X86_ISA}" restored)
                set(${flags} "${restored}" CACHE STRING "" FORCE)
            endif()
        endforeach()
    endif()
else()
    add_compile_options(-fsigned-char)
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# the SDK: sdk/ here, two folders up inside the SDK's templates, a checkout beside this repository, else downloaded
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/sdk/cmake/XbeRecomp.cmake)
    set(SDK ${CMAKE_CURRENT_SOURCE_DIR}/sdk)
elseif(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/../../cmake/XbeRecomp.cmake)
    set(SDK ${CMAKE_CURRENT_SOURCE_DIR}/../..)
elseif(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/../XboxXBE-Recomp/cmake/XbeRecomp.cmake)
    set(SDK ${CMAKE_CURRENT_SOURCE_DIR}/../XboxXBE-Recomp)
else()
    include(FetchContent)
    FetchContent_Declare(xbe_sdk GIT_REPOSITORY https://github.com/TGP482/XboxXBE-Recomp.git GIT_TAG main)
    FetchContent_MakeAvailable(xbe_sdk)
    set(SDK ${xbe_sdk_SOURCE_DIR})
endif()
include(${SDK}/cmake/XbeRecomp.cmake)

add_executable(hulk_disasm tools/disasm.cpp)
target_include_directories(hulk_disasm PRIVATE ${SDK}/runtime)
target_link_libraries(hulk_disasm PRIVATE Zydis)

# the loader players start, Hulk Recompiled.exe beside assets and game (tools/loader.cpp). The same source builds
# Hulk Recompiled on Linux, where it execs game/HulkRecompiled; WIN32 only picks the Windows subsystem.
add_executable(hulk_loader WIN32 tools/loader.cpp)
set_target_properties(hulk_loader PROPERTIES OUTPUT_NAME "Hulk Recompiled")
if(WIN32)
    target_link_libraries(hulk_loader PRIVATE shell32)
endif()

# Hulk Mod Tool.exe: copies the files out of the game's archives for modding (tools/modtool.cpp)
add_executable(hulk_modtool tools/modtool.cpp src/common/rcf.cpp ${SDK}/runtime/kernel/disc.cpp)
set_target_properties(hulk_modtool PROPERTIES OUTPUT_NAME "Hulk Mod Tool")
target_include_directories(hulk_modtool PRIVATE src ${SDK}/runtime)

if(WIN32)
    # Hulk Mod Studio.exe: an OpenIV-style GUI for browsing the game's archives and managing mods (tools/modstudio.cpp)
    add_executable(hulk_modstudio WIN32 tools/modstudio.cpp tools/modstudio.rc src/common/rcf.cpp ${SDK}/runtime/kernel/disc.cpp)
    set_target_properties(hulk_modstudio PROPERTIES OUTPUT_NAME "Hulk Mod Studio")
    target_compile_definitions(hulk_modstudio PRIVATE UNICODE _UNICODE)
    target_include_directories(hulk_modstudio PRIVATE src ${SDK}/runtime)
    target_link_libraries(hulk_modstudio PRIVATE comctl32 comdlg32 shell32 ole32)
    # CMake asks the linker for a manifest; ours adds the common controls v6 theme and per-monitor dpi
    target_link_options(hulk_modstudio PRIVATE "-Wl,/MANIFESTINPUT:${CMAKE_CURRENT_SOURCE_DIR}/tools/modstudio.manifest")
endif()

enable_testing()
# The game's own systems, tested without a window or a GPU, so they build and run on every host the port supports
add_executable(hulk_simulation_tests tests/simulation.cpp)
target_include_directories(hulk_simulation_tests PRIVATE src)
add_test(NAME simulation_render_independence COMMAND hulk_simulation_tests)
add_executable(hulk_vehicle_spring_tests tests/vehicle_spring.cpp)
target_include_directories(hulk_vehicle_spring_tests PRIVATE src)
add_test(NAME vehicle_spring_tilted_offset COMMAND hulk_vehicle_spring_tests)

add_executable(hulk_missile_charge_tests tests/missile_charge.cpp)
target_include_directories(hulk_missile_charge_tests PRIVATE src)
add_test(NAME missile_pack_full_charge COMMAND hulk_missile_charge_tests)
add_executable(hulk_analysis_tests tests/analysis.cpp ${SDK}/tools/recomp/analysis.cpp)
target_include_directories(hulk_analysis_tests PRIVATE ${SDK}/runtime ${SDK}/tools/recomp)
target_link_libraries(hulk_analysis_tests PRIVATE Zydis)
add_test(NAME vtable_method_discovery COMMAND hulk_analysis_tests)
add_executable(hulk_kernel_io_tests tests/kernel_io.cpp ${SDK}/runtime/kernel/io_completion.cpp)
target_include_directories(hulk_kernel_io_tests PRIVATE ${SDK}/runtime)
add_test(NAME kernel_io_completion COMMAND hulk_kernel_io_tests)
add_executable(hulk_display_menu_tests tests/display_menu.cpp src/common/display_menu.cpp src/common/mission_menu.cpp src/common/cheats.cpp src/common/view.cpp
    src/common/rcf.cpp src/common/language.cpp src/common/native_controls.cpp src/common/bindings.cpp src/common/binding_prompts.cpp)
target_include_directories(hulk_display_menu_tests PRIVATE src ${SDK}/runtime)
target_link_libraries(hulk_display_menu_tests PRIVATE tomlplusplus::tomlplusplus)
# the cement library comes from the player's own game files, which are not in the repository: no assets, no test
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/assets/misc.rcf)
    add_test(NAME display_menu_rcf COMMAND hulk_display_menu_tests ${CMAKE_CURRENT_SOURCE_DIR}/assets/misc.rcf)
endif()
add_executable(hulk_cheat_tests tests/cheats.cpp src/common/cheats.cpp src/common/settings_ui.cpp src/common/bindings.cpp)
target_include_directories(hulk_cheat_tests PRIVATE src ${SDK}/runtime)
target_link_libraries(hulk_cheat_tests PRIVATE tomlplusplus::tomlplusplus)
add_test(NAME cheat_preference COMMAND hulk_cheat_tests)
add_executable(hulk_native_screen_tests tests/native_screen.cpp src/common/native_screen.cpp)
target_include_directories(hulk_native_screen_tests PRIVATE src ${SDK}/runtime)
add_test(NAME native_keybind_page_lifecycle COMMAND hulk_native_screen_tests)

foreach(region IN ITEMS eu usa)
    add_executable(hulk_hint_${region}_tests tests/binding_prompts.cpp src/common/bindings.cpp
        src/common/binding_prompts.cpp src/common/native_hints.cpp)
    target_include_directories(hulk_hint_${region}_tests PRIVATE src ${SDK}/runtime)
    target_link_libraries(hulk_hint_${region}_tests PRIVATE tomlplusplus::tomlplusplus)
    if(region STREQUAL "usa")
        target_compile_definitions(hulk_hint_${region}_tests PRIVATE HULK_USA=1)
    endif()
    add_test(NAME live_binding_hints_${region} COMMAND hulk_hint_${region}_tests)
endforeach()

# Portable input, mouse, bindings and native controls tests
set(HULK_INPUT_SOURCES src/common/keyboard.cpp src/common/mouse_look.cpp src/common/bindings.cpp src/common/input_mapping.cpp)
add_executable(hulk_input_tests tests/keyboard.cpp ${HULK_INPUT_SOURCES})
target_include_directories(hulk_input_tests PRIVATE src ${SDK}/runtime)
target_link_libraries(hulk_input_tests PRIVATE tomlplusplus::tomlplusplus)
target_compile_definitions(hulk_input_tests PRIVATE HULK_KEYBOARD_HEADLESS_TEST=1)
add_test(NAME keyboard_input_lifecycle COMMAND hulk_input_tests)
add_executable(hulk_input_usa_tests tests/keyboard.cpp ${HULK_INPUT_SOURCES})
target_include_directories(hulk_input_usa_tests PRIVATE src ${SDK}/runtime)
target_link_libraries(hulk_input_usa_tests PRIVATE tomlplusplus::tomlplusplus)
target_compile_definitions(hulk_input_usa_tests PRIVATE HULK_KEYBOARD_HEADLESS_TEST=1 HULK_USA=1)
add_test(NAME keyboard_input_lifecycle_usa COMMAND hulk_input_usa_tests)

add_executable(hulk_mouse_tests tests/mouse_look.cpp ${HULK_INPUT_SOURCES} src/common/settings_ui.cpp src/common/cheats.cpp)
target_include_directories(hulk_mouse_tests PRIVATE src ${SDK}/runtime)
target_compile_definitions(hulk_mouse_tests PRIVATE HULK_KEYBOARD_HEADLESS_TEST=1)
target_link_libraries(hulk_mouse_tests PRIVATE tomlplusplus::tomlplusplus)
add_test(NAME mouse_look_and_settings COMMAND hulk_mouse_tests)
add_executable(hulk_bindings_tests tests/bindings.cpp src/common/bindings.cpp)
target_include_directories(hulk_bindings_tests PRIVATE src)
target_link_libraries(hulk_bindings_tests PRIVATE tomlplusplus::tomlplusplus)
add_test(NAME configurable_bindings COMMAND hulk_bindings_tests)
add_executable(hulk_controls_tests tests/native_controls.cpp src/common/native_controls.cpp src/common/bindings.cpp)
target_include_directories(hulk_controls_tests PRIVATE src ${SDK}/runtime)
target_link_libraries(hulk_controls_tests PRIVATE tomlplusplus::tomlplusplus)
add_test(NAME native_controls_interaction COMMAND hulk_controls_tests)
add_executable(hulk_controls_usa_tests tests/native_controls.cpp src/common/native_controls.cpp src/common/bindings.cpp)
target_include_directories(hulk_controls_usa_tests PRIVATE src ${SDK}/runtime)
target_compile_definitions(hulk_controls_usa_tests PRIVATE HULK_USA=1)
target_link_libraries(hulk_controls_usa_tests PRIVATE tomlplusplus::tomlplusplus)
add_test(NAME native_controls_interaction_usa COMMAND hulk_controls_usa_tests)

file(GLOB XBE_HOST_SOURCES CONFIGURE_DEPENDS src/*/*.cpp)
list(FILTER XBE_HOST_SOURCES EXCLUDE REGEX "/src/game(_usa)?/")

# partitions as xbe_symbols wrote them into config/game.toml
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS config/game.toml)
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/config/game.toml)
    file(STRINGS config/game.toml GAME_PARTITIONS REGEX "^partitions *=")
    string(REGEX MATCH "[0-9]+" GAME_PARTITIONS "${GAME_PARTITIONS}")
endif()
# no config yet: build.bat writes it with xbe_symbols, the change reconfigures
if(NOT GAME_PARTITIONS)
    set(GAME_PARTITIONS 8)
endif()

# The recompiled image, its shared library and the assets beside them.
# On Linux CI without assets/default.xbe, add_xbe_image still builds the host executable + compiler headers.
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/assets/default.xbe OR NOT WIN32)
    # target name = GAME_EXE in build.bat, xbe = GAME_XBE
    add_xbe_image(HulkRecompiled default.xbe game.toml ${GAME_PARTITIONS} game)
    if(TARGET HulkRecompiled_code)
        set_property(TARGET HulkRecompiled_code APPEND PROPERTY LINK_DEPENDS $<TARGET_FILE:HulkRecompiled>)
    endif()

    # The North American release (USA, Asia) is another build of the game: its own config and hooks at its own
    # addresses (src/common/addresses.h), built when that disc's default.xbe is in assets/usa (or on Linux host builds)
    set(HULK_TARGETS HulkRecompiled)
    if((EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/assets/usa/default.xbe OR NOT WIN32) AND EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/config/game_usa.toml)
        set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS config/game_usa.toml)
        file(STRINGS config/game_usa.toml USA_PARTITIONS REGEX "^partitions *=")
        string(REGEX MATCH "[0-9]+" USA_PARTITIONS "${USA_PARTITIONS}")
        add_xbe_image(HulkRecompiledUSA usa/default.xbe game_usa.toml ${USA_PARTITIONS} game_usa)
        target_compile_definitions(HulkRecompiledUSA PRIVATE HULK_USA=1)
        if(TARGET HulkRecompiledUSA_code)
            set_property(TARGET HulkRecompiledUSA_code APPEND PROPERTY LINK_DEPENDS $<TARGET_FILE:HulkRecompiledUSA>)
        endif()
        list(APPEND HULK_TARGETS HulkRecompiledUSA)
    endif()

    option(HULK_DIAGNOSTICS "Keep detailed runtime logs during port bring-up" ON)
    if(HULK_DIAGNOSTICS)
        foreach(target ${HULK_TARGETS})
            target_compile_options(${target} PRIVATE -UNDEBUG)
        endforeach()
    endif()
endif()
