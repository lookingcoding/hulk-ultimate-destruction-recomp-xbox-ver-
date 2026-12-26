# A guest DSO can resolve its own weak sub_* before searching its DT_NEEDED
# libraries. Import only the host's strong overrides; retain every __imp__ body.
execute_process(COMMAND "${NM}" -D --defined-only --format=posix "${HOST}"
                OUTPUT_VARIABLE symbols COMMAND_ERROR_IS_FATAL ANY)
set(text "#pragma once\n#include \"cpu/x86_ops.h\"\n")
string(REPLACE "\n" ";" lines "${symbols}")
foreach(line IN LISTS lines)
    if(line MATCHES "^(sub_[0-9A-F]+) T ")
        string(APPEND text "#define HULK_HOST_${CMAKE_MATCH_1} ,\n")
    endif()
endforeach()
if(NOT text MATCHES "HULK_HOST_sub_")
    message(FATAL_ERROR "No guest hooks exported by ${HOST}")
endif()
# A defined host marker expands to a comma (two arguments), an unknown
# marker to one. This also applies to X86_TRACED_FUNC via X86_WEAK_FUNC.
string(APPEND text [=[
#undef X86_WEAK_FUNC
#define HULK_SKIP(name, impl)
#define HULK_FALLBACK(name, impl) \
    extern "C" __attribute__((weak, noinline)) void name(X86Context& __restrict ctx, uint8_t* base) { impl(ctx, base); }
#define HULK_SELECT(a, b, selected, ...) selected
#define HULK_CHOOSE(...) HULK_SELECT(__VA_ARGS__, HULK_SKIP, HULK_FALLBACK)
#define X86_WEAK_FUNC(name, impl) HULK_CHOOSE(HULK_HOST_##name)(name, impl)
]=])
file(WRITE "${HEADER}" "${text}")
