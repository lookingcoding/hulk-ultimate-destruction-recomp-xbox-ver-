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
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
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

std::string ParentDir(const std::string& path) {
    size_t slash = path.find_last_of('/');
    if (slash == std::string::npos) return ".";
    if (slash == 0) return "/";
    return path.substr(0, slash);
}

// /proc/self/exe is the loader's own path wherever it was started from: the folder beside it holds game/ in an
// AppImage, a Steam install or a plain build folder, whatever the working directory is.
std::string ExeDir() {
    std::string path(4096, '\0');
    ssize_t n = ::readlink("/proc/self/exe", path.data(), path.size() - 1);
    if (n <= 0) return ".";
    path.resize(size_t(n));
    return ParentDir(path);
}

// An absolute path, so the game (which resolves APPIMAGE again after the loader's chdir) finds the same folder.
// realpath also resolves a symlink to the AppImage, matching the runtime's weakly_canonical(APPIMAGE).
std::string ResolvePath(const char* path) {
    if (char* resolved = ::realpath(path, nullptr)) {
        std::string out(resolved);
        std::free(resolved);
        return out;
    }
    std::string raw(path ? path : "");
    if (raw.empty() || raw[0] == '/') return raw;
    char cwd[4096] = {};
    if (!::getcwd(cwd, sizeof(cwd))) return raw;
    std::string out(cwd);
    if (out.empty() || out.back() != '/') out += '/';
    return out + raw;
}

// A dialog on the player's desktop when zenity, kdialog or xmessage is installed, stderr otherwise (a terminal, a
// Steam log or journalctl). The launcher has no window of its own to show one in.
void Report(const std::string& text) {
    if (std::getenv("DISPLAY") || std::getenv("WAYLAND_DISPLAY")) {
        for (const char* tool : {"zenity", "kdialog", "xmessage"}) {
            pid_t pid = ::fork();
            if (pid == 0) {
                if (std::strcmp(tool, "zenity") == 0)
                    ::execlp(tool, tool, "--error", "--no-markup", "--title", "Hulk Recompiled", "--text", text.c_str(),
                             static_cast<char*>(nullptr));
                else if (std::strcmp(tool, "kdialog") == 0)
                    ::execlp(tool, tool, "--title", "Hulk Recompiled", "--error", text.c_str(),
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

enum class AssetsState { Existing, Created, Unavailable };

// The runtime looks for assets/ beside ExeDir() (the AppImage folder, or the game binaries in a plain build) and up
// to five folders above it. Use the first one it will find, or create it beside the AppImage when there is none.
std::string FindOrCreateAssets(const std::string& base, AssetsState& state) {
    std::string dir = base;
    for (int i = 0; i < 6; i++) {
        std::string candidate = dir + "/assets";
        struct stat st {};
        if (::stat(candidate.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
            state = AssetsState::Existing;
            return candidate;
        }
        std::string parent = ParentDir(dir);
        if (parent == dir) break;
        dir = parent;
    }
    std::string candidate = base + "/assets";
    if (::mkdir(candidate.c_str(), 0755) == 0) {
        state = AssetsState::Created;
        return candidate;
    }
    struct stat st {};
    if (::stat(candidate.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) state = AssetsState::Existing;
    else state = AssetsState::Unavailable;
    return candidate;
}

void WriteAssetsNote(const std::string& assets) {
    const std::string path = assets + "/PUT YOUR GAME ISO HERE.txt";
    if (IsFile(path)) return;
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_EXCL, 0644);
    if (fd < 0) return;
    const char note[] =
        "Put your own Xbox disc image of The Incredible Hulk: Ultimate Destruction in this folder, then start\n"
        "Hulk Recompiled again.\n"
        "\n"
        "- Any .iso or .xiso file name works. The game checks the image when it starts: it must be an Xbox\n"
        "  disc with the game's default.xbe on it.\n"
        "- Or put the extracted game files here instead, with default.xbe in this folder.\n"
        "- This folder belongs next to the AppImage (or the game folder for a plain build). Saves, settings\n"
        "  and logs are written next to the AppImage too.\n"
        "\n"
        "No game files are included with this download.\n";
    const char* p = note;
    size_t left = sizeof(note) - 1;
    while (left > 0) {
        ssize_t n = ::write(fd, p, left);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (!n) break;
        p += n;
        left -= size_t(n);
    }
    ::close(fd);
}

// Matches what the runtime accepts in assets/: default.xbe directly in it, or an .iso/.xiso file of any name.
bool HasGameFiles(const std::string& assets) {
    DIR* dir = ::opendir(assets.c_str());
    if (!dir) return false;
    bool found = false;
    while (struct dirent* entry = ::readdir(dir)) {
        const char* name = entry->d_name;
        if (std::strcmp(name, ".") == 0 || std::strcmp(name, "..") == 0) continue;
        std::string filename = name;
        bool is_xbe = filename == "default.xbe";
        bool is_iso = false;
        size_t dot = filename.find_last_of('.');
        if (dot != std::string::npos && dot != 0) {
            std::string ext = filename.substr(dot);
            for (char& c : ext) c = char(std::tolower(static_cast<unsigned char>(c)));
            is_iso = ext == ".iso" || ext == ".xiso";
        }
        if ((is_xbe || is_iso) && IsFile(assets + "/" + filename)) {
            found = true;
            break;
        }
    }
    ::closedir(dir);
    return found;
}

}  // namespace

int main(int argc, char** argv) {
    std::string dir = ExeDir();
    std::string appimage_path;
    if (const char* appimage = std::getenv("APPIMAGE"); appimage && *appimage) appimage_path = ResolvePath(appimage);
    std::string appimage_dir = appimage_path.empty() ? std::string() : ParentDir(appimage_path);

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

    AssetsState assets_state = AssetsState::Unavailable;
    std::string assets = FindOrCreateAssets(work_dir, assets_state);
    if (!HasGameFiles(assets)) {
        // An ancestor's assets directory might belong to another application.
        if (assets_state == AssetsState::Created) WriteAssetsNote(assets);
        std::string text = "Hulk Recompiled could not find any game files in:\n  " + assets + "\n\n";
        if (assets_state == AssetsState::Created)
            text += "The assets folder was just created. Put your Xbox disc image (.iso or .xiso) or the extracted "
                    "game files (default.xbe) in it, then start Hulk Recompiled again.";
        else if (assets_state == AssetsState::Existing)
            text += "Put your Xbox disc image (.iso or .xiso) or the extracted game files (default.xbe) in that "
                    "folder, then start Hulk Recompiled again.";
        else
            text += "The assets folder could not be created there. Move the AppImage to a writable folder, create an "
                    "assets folder next to it, put your game files in it, then start Hulk Recompiled again.";
        Report(text);
        return 1;
    }

    // The game resolves APPIMAGE again after the chdir below, so give it the absolute path instead of a relative one.
    if (!appimage_path.empty()) ::setenv("APPIMAGE", appimage_path.c_str(), 1);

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
    const int result = WIFEXITED(status) ? WEXITSTATUS(status) : 1;
    if (result != 0) {
        // The game's disc and compiler diagnostics otherwise go only to stderr on Linux.
        Report("Hulk Recompiled stopped (" +
               (WIFSIGNALED(status) ? "signal " + std::to_string(WTERMSIG(status))
                                    : "exit code " + std::to_string(result)) +
               ").\n\nGame files: " + assets + "\nCheck the latest log in " + work_dir + "/logs for details.");
    }
    return result;
}

#endif
