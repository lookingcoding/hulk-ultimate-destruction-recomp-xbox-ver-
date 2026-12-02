// Hulk Mod Tool: copies every file out of the game's archives into a folder, with the paths a mod uses
// (src/common/mods.h). It reads the game in assets like the game does: the extracted files, else the first disc image.
//   Hulk Mod Tool                 extract to "Game Files" beside the assets folder
//   Hulk Mod Tool <folder>        extract to that folder
// Files already there are left alone. Windows adds .exe to the name; Linux installs it as Hulk Mod Tool.
#include <algorithm>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <cwctype>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>
#include <string>
#include <type_traits>
#include <vector>
#include "common/rcf.h"
#include "kernel/disc.h"
#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#else
#include <climits>
#include <unistd.h>
#endif

namespace fs = std::filesystem;

namespace {

#ifdef _WIN32
using PathChar = wchar_t;  // the Win32 API and std::filesystem both speak UTF-16 there
#else
using PathChar = char;
#endif
using PathString = std::basic_string<PathChar>;

#ifdef _WIN32

fs::path ExePath() {
    std::wstring p(32768, L'\0');
    p.resize(GetModuleFileNameW(nullptr, p.data(), DWORD(p.size())));
    return fs::path(p);
}

#else

// /proc/self/exe: the tool's own path, so the assets folder is found however the tool was started (AppImage too)
fs::path ExePath() {
    std::string p(PATH_MAX, '\0');
    ssize_t n = ::readlink("/proc/self/exe", p.data(), p.size() - 1);
    return n > 0 ? fs::path(std::string(p.data(), size_t(n))) : fs::path{};
}

#endif

fs::path ExeDir() { return ExePath().parent_path(); }

// case-insensitive, like the Win32 file system: the archive names use either case
PathChar LowerChar(PathChar c) {
    if constexpr (std::is_same_v<PathChar, wchar_t>)
        return PathChar(std::towlower(c));
    else
        return PathChar(std::tolower(static_cast<unsigned char>(c)));
}

PathString Lower(PathString s) {
    for (PathChar& c : s) c = LowerChar(c);
    return s;
}

bool EndsWithNoCase(const std::string& s, const char* suffix) {
    size_t n = std::strlen(suffix);
    if (s.size() < n) return false;
    for (size_t i = 0; i < n; i++)
        if (std::tolower(static_cast<unsigned char>(s[s.size() - n + i])) !=
            std::tolower(static_cast<unsigned char>(suffix[i])))
            return false;
    return true;
}

std::shared_ptr<FILE> OpenFile(const fs::path& path) {
    auto close = [](FILE* f) {
        if (f) std::fclose(f);
    };
#ifdef _WIN32
    return std::shared_ptr<FILE>(_wfopen(path.c_str(), L"rb"), close);
#else
    return std::shared_ptr<FILE>(std::fopen(path.c_str(), "rb"), close);
#endif
}

bool SeekFile(FILE* f, uint64_t at) {
#ifdef _WIN32
    return _fseeki64(f, int64_t(at), SEEK_SET) == 0;
#else
    return fseeko(f, off_t(at), SEEK_SET) == 0;
#endif
}

// A terminal-only "Press Enter": a tool started from a desktop file, Steam or a script has no one to press it.
bool Interactive() {
#ifdef _WIN32
    return true;  // double-clicked, so the console closes as soon as this returns
#else
    return ::isatty(::STDIN_FILENO) != 0;
#endif
}

fs::path FindAssets() {
    fs::path dir = ExeDir();
    std::error_code ec;
    for (int i = 0; i < 6; i++) {
        if (fs::is_directory(dir / "assets", ec)) return dir / "assets";
        if (!dir.has_parent_path() || dir.parent_path() == dir) break;
        dir = dir.parent_path();
    }
    return {};
}

// one archive of the game: its name, size and a read
struct Source {
    std::string name;
    uint64_t size;
    hulk::ReadFn read;
};

size_t g_written = 0, g_kept = 0, g_failed = 0;

void Extract(const Source& src, const fs::path& out, std::ofstream& index) {
    std::optional<hulk::Rcf> rcf = hulk::ReadRcf(src.size, src.read);
    if (!rcf) {
        std::cout << "  " << src.name << ": not an archive, skipped\n";
        return;
    }
    std::cout << "  " << src.name << ": " << rcf->files.size() << " files\n" << std::flush;
    std::vector<uint8_t> buf;
    for (const hulk::Rcf::File& f : rcf->files) {
        index << f.name << "\t" << src.name << "\t" << rcf->Size(f.entry) << "\r\n";
        std::string rel = f.name;
        std::replace(rel.begin(), rel.end(), '\\', '/');
        if (rel.find("..") != std::string::npos || rel.empty() || rel[0] == '/' || rel.find(':') != std::string::npos) {
            g_failed++;
            continue;
        }
        fs::path target = out / fs::path(rel).make_preferred();
        std::error_code ec;
        if (fs::exists(target, ec)) {
            g_kept++;
            continue;
        }
        fs::create_directories(target.parent_path(), ec);
        buf.resize(rcf->Size(f.entry));
        size_t got = src.read(rcf->Offset(f.entry), buf.data(), buf.size());
        if (got != buf.size()) {
            g_failed++;
            continue;
        }
        std::ofstream file(target, std::ios::binary);
        if (!file.write(reinterpret_cast<const char*>(buf.data()), buf.size())) {
            file.close();
            fs::remove(target, ec);  // a partial file would be kept as already there the next run
            g_failed++;
            continue;
        }
        g_written++;
    }
}

}  // namespace

int Run(int argc, PathChar** argv) {
    fs::path assets = FindAssets();
    if (assets.empty()) {
        std::cout << "No assets folder found beside or above this tool.\n";
        if (Interactive()) std::cin.get();
        return 1;
    }
    fs::path out = argc > 1 ? fs::path(argv[1]) : assets.parent_path() / "Game Files";
    std::error_code ec;
    fs::create_directories(out, ec);
    std::cout << "Hulk Mod Tool: extracting the game's files to " << out.string() << "\n";
    std::ofstream index(out / "file list.txt", std::ios::binary);
    index << "path inside the archive\tarchive\tbytes\r\n";

    const PathString rcf_ext = Lower(fs::path(".rcf").native());
    if (fs::exists(assets / "default.xbe", ec)) {
        std::cout << "From the extracted game in " << assets.string() << "\n";
        for (auto& e : fs::directory_iterator(assets, ec)) {
            if (!e.is_regular_file(ec) || Lower(e.path().extension().native()) != rcf_ext) continue;
            auto path = e.path();
            auto fp = OpenFile(path);
            if (!fp) continue;
            Source src{path.filename().string(), uint64_t(fs::file_size(path, ec)),
                       [fp](uint64_t at, void* dst, size_t n) {
                           if (!SeekFile(fp.get(), at)) return size_t(0);
                           return std::fread(dst, 1, n, fp.get());
                       }};
            Extract(src, out, index);
        }
    } else {
        const PathString iso_ext = Lower(fs::path(".iso").native());
        std::vector<fs::path> isos;
        for (auto& e : fs::directory_iterator(assets, ec)) {
            if (Lower(e.path().extension().native()) == iso_ext) isos.push_back(e.path());
        }
        std::sort(isos.begin(), isos.end());
        kernel::Disc disc;
        std::string error;
        bool open = false;
        for (const fs::path& iso : isos)
            if ((open = disc.Open(iso, error))) {
                std::cout << "From the disc image " << iso.filename().string() << "\n";
                break;
            }
        if (!open) {
            std::cout << "No game in " << assets.string() << ": put your disc image (.iso) there first.\n";
            if (Interactive()) std::cin.get();
            return 1;
        }
        const kernel::Disc::Entry* root = disc.Find(std::vector<std::string>{});
        if (!root) {
            std::cout << "The disc image in " << assets.string() << " has no file table.\n";
            if (Interactive()) std::cin.get();
            return 1;
        }
        for (const kernel::Disc::Entry& e : root->children) {
            if (e.dir || !EndsWithNoCase(e.name, ".rcf")) continue;
            Source src{e.name, e.size, [&disc, &e](uint64_t at, void* dst, size_t n) -> size_t {
                           size_t total = 0;
                           while (total < n) {
                               uint32_t chunk = uint32_t(std::min<size_t>(n - total, 0x10000000));
                               uint32_t got = disc.Read(e, at + total, static_cast<uint8_t*>(dst) + total, chunk);
                               total += got;
                               if (got < chunk) break;
                           }
                           return total;
                       }};
            Extract(src, out, index);
        }
    }
    std::cout << "\nDone: " << g_written << " files written, " << g_kept << " already there";
    if (g_failed) std::cout << ", " << g_failed << " failed";
    std::cout << ".\nCopy a file into mods" <<
#ifdef _WIN32
                     "\\<your mod name>\\"
#else
                     "/<your mod name>/"
#endif
              << " with the same path, edit it, and start the game.\n"
              << "Press Enter to close.\n";
    if (argc <= 1 && Interactive()) std::cin.get();
    return g_failed ? 1 : 0;
}

#ifdef _WIN32
int wmain(int argc, wchar_t** argv) { return Run(argc, argv); }
#else
int main(int argc, char** argv) { return Run(argc, argv); }
#endif
