// Hulk Recompiled, the loader players start (Hulk Recompiled.exe on Windows). The game's executables, one per disc of
// the game, are in game/ with their compiler, settings and saves; the loader starts the first, which hands over to the
// one built for the disc in assets (src/common/release.cpp) and finds assets in the folder above its own.
#include <string>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shellapi.h>
#else
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

#ifdef _WIN32

namespace {

bool IsFile(const std::wstring& path) {
    DWORD a = GetFileAttributesW(path.c_str());
    return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY);
}

}  // namespace

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    std::wstring dir(MAX_PATH, L'\0');
    dir.resize(GetModuleFileNameW(nullptr, dir.data(), DWORD(dir.size())));
    dir.resize(dir.find_last_of(L"\\/"));

    // game\ in a release; beside the loader in the build output
    std::wstring game = dir + L"\\game";
    if (!IsFile(game + L"\\HulkRecompiled.exe")) game = dir;
    std::wstring exe = game + L"\\HulkRecompiled.exe";

    std::wstring command = L"\"" + exe + L"\"";
    int argc = 0;
    if (wchar_t** argv = CommandLineToArgvW(GetCommandLineW(), &argc)) {
        for (int i = 1; i < argc; i++) command += L" \"" + std::wstring(argv[i]) + L"\"";
        LocalFree(argv);
    }
    STARTUPINFOW si{sizeof(si)};
    PROCESS_INFORMATION pi{};
    if (!IsFile(exe) ||
        !CreateProcessW(exe.c_str(), command.data(), nullptr, nullptr, FALSE, 0, nullptr, game.c_str(), &si, &pi)) {
        MessageBoxW(nullptr, L"The game folder is missing files. Extract the whole download again, then start the game.",
                    L"Hulk Recompiled", MB_ICONERROR);
        return 1;
    }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}

#else

namespace {

bool IsFile(const std::string& path) {
    struct stat st {};
    return ::stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode);
}

// /proc/self/exe is the loader's own path wherever it was started from: the folder beside it holds game/ in an
// AppImage, a Steam install or a plain build folder, whatever the working directory is.
std::string ExeDir() {
    std::string path(4096, '\0');
    ssize_t n = ::readlink("/proc/self/exe", path.data(), path.size() - 1);
    if (n <= 0) return ".";
    path.resize(size_t(n));
    size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? std::string(".") : path.substr(0, slash);
}

std::string AppImageDir() {
    const char* appimage = std::getenv("APPIMAGE");
    if (!appimage || !*appimage) return {};
    std::string path = appimage;
    if (char* resolved = ::realpath(appimage, nullptr)) {
        path = resolved;
        std::free(resolved);
    }
    size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? std::string(".") : path.substr(0, slash);
}

// A dialog on the player's desktop when zenity or xmessage is installed, stderr otherwise (a terminal, a Steam log or
// journalctl). The launcher has no window of its own to show one in.
void Report(const std::string& text) {
    if (std::getenv("DISPLAY") || std::getenv("WAYLAND_DISPLAY")) {
        for (const char* tool : {"zenity", "xmessage"}) {
            pid_t pid = ::fork();
            if (pid == 0) {
                if (std::strcmp(tool, "zenity") == 0)
                    ::execlp(tool, tool, "--error", "--title", "Hulk Recompiled", "--text", text.c_str(),
                             static_cast<char*>(nullptr));
                else
                    ::execlp(tool, tool, "-center", text.c_str(), static_cast<char*>(nullptr));
                ::_exit(127);  // no such tool, or no display to show it on
            }
            int status = 0;
            if (pid < 0) break;
            while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {
            }
            if (WIFEXITED(status) && WEXITSTATUS(status) != 127) return;
        }
    }
    std::fprintf(stderr, "Hulk Recompiled: %s\n", text.c_str());
}

}  // namespace

int main(int argc, char** argv) {
    std::string dir = ExeDir();
    std::string appimage_dir = AppImageDir();

    // External game/ beside the outer APPIMAGE file overrides the bundled game/ inside APPDIR.
    std::string game;
    std::string exe;
    if (!appimage_dir.empty() && IsFile(appimage_dir + "/game/HulkRecompiled")) {
        game = appimage_dir + "/game";
        exe = game + "/HulkRecompiled";
    } else if (IsFile(dir + "/game/HulkRecompiled")) {
        game = dir + "/game";
        exe = game + "/HulkRecompiled";
    } else {
        game = dir;
        exe = game + "/HulkRecompiled";
    }
    std::string work_dir = appimage_dir.empty() ? game : appimage_dir;

    if (!IsFile(exe)) {
        Report("The game folder is missing files. Extract the whole download again, then start the game.");
        return 1;
    }
    if (::access(exe.c_str(), X_OK) != 0) {
        Report("HulkRecompiled is not executable. Run \"chmod +x game/HulkRecompiled\" in the game folder, then start "
               "the game again.");
        return 1;
    }

    // the game's folder is its working directory: it finds assets above it and its saves beside it
    std::vector<std::string> args{exe};
    for (int i = 1; i < argc; i++) args.emplace_back(argv[i]);
    std::vector<char*> cargs;
    for (std::string& a : args) cargs.push_back(a.data());
    cargs.push_back(nullptr);

    pid_t pid = ::fork();
    if (pid < 0) {
        Report("Could not start the game. Extract the whole download again, then start the game.");
        return 1;
    }
    if (pid == 0) {
        if (::chdir(work_dir.c_str()) == 0) ::execv(exe.c_str(), cargs.data());
        ::_exit(127);
    }
    int status = 0;
    while (::waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return 1;
    }
    return WIFEXITED(status) ? WEXITSTATUS(status) : 1;
}

#endif
