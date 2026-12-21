// The Debian toolkit normally uses passwd and /usr/share, neither of which
// describes the private Android app directory. Loaded only by the Debian ELFs.
#include <base/paths.h>
#include <cstdlib>
#include <string_view>
#include <pwd.h>
#include <unistd.h>
#include <cerrno>
#include <cstring>
#include <dlfcn.h>

namespace cutefish::base::paths {
std::string home() { return std::getenv("HOME"); }
std::string runtimeDirectory() { return std::getenv("XDG_RUNTIME_DIR"); }
std::vector<std::string> dataDirectories()
{
    const char* value = std::getenv("XDG_DATA_DIRS");
    if (!value)
        return {};
    std::vector<std::string> directories;
    std::string_view remaining(value);
    while (!remaining.empty()) {
        const auto separator = remaining.find(':');
        const auto directory = remaining.substr(0, separator);
        if (!directory.empty() && directory.front() == '/')
            directories.emplace_back(directory);
        if (separator == std::string_view::npos)
            break;
        remaining.remove_prefix(separator + 1);
    }
    return directories;
}
}

// Android app UIDs have no entry in the host passwd database. The private
// session bus needs an identity for EXTERNAL authentication.
extern "C" int getpwuid_r(uid_t uid, struct passwd* pwd, char* buffer,
                            size_t size, struct passwd** result)
{
    *result = nullptr;
    if (uid != getuid()) {
        using Lookup = int (*)(uid_t, struct passwd*, char*, size_t, struct passwd**);
        static auto original = reinterpret_cast<Lookup>(dlsym(RTLD_NEXT, "getpwuid_r"));
        return original ? original(uid, pwd, buffer, size, result) : ENOENT;
    }
    const char* home = std::getenv("HOME");
    if (!home) home = "/";
    const char* fields[] = {"cutefish", "x", "Cutefish", home, "/bin/sh"};
    size_t needed = 0;
    for (const char* field : fields) needed += std::strlen(field) + 1;
    if (size < needed) return ERANGE;
    char* slots[5];
    for (int i = 0; i < 5; ++i) {
        slots[i] = buffer;
        const size_t length = std::strlen(fields[i]) + 1;
        std::memcpy(buffer, fields[i], length);
        buffer += length;
    }
    pwd->pw_name = slots[0];
    pwd->pw_passwd = slots[1];
    pwd->pw_uid = uid;
    pwd->pw_gid = getgid();
    pwd->pw_gecos = slots[2];
    pwd->pw_dir = slots[3];
    pwd->pw_shell = slots[4];
    *result = pwd;
    return 0;
}

extern "C" struct passwd* getpwuid(uid_t uid)
{
    if (uid != getuid()) {
        using Lookup = struct passwd* (*)(uid_t);
        static auto original = reinterpret_cast<Lookup>(dlsym(RTLD_NEXT, "getpwuid"));
        return original ? original(uid) : nullptr;
    }
    static thread_local struct passwd pwd;
    static thread_local char buffer[4096];
    struct passwd* result = nullptr;
    return getpwuid_r(uid, &pwd, buffer, sizeof(buffer), &result) == 0 ? result : nullptr;
}
