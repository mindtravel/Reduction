/* A disposable worker. It only uses paths, a listener and a child owned by the test. */
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <windows.h>
#include <stdio.h>
#include <wchar.h>

static int failure(const char *op) {
    fprintf(stderr, "%s failed (%lu)\n", op, GetLastError());
    return 90;
}

static BOOL marker(const wchar_t *path, const char *s) {
    HANDLE file = CreateFileW(path, GENERIC_WRITE, FILE_SHARE_READ, NULL, CREATE_ALWAYS, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) return FALSE;
    DWORD bytes;
    BOOL ok = WriteFile(file, s, (DWORD)strlen(s), &bytes, NULL);
    CloseHandle(file);
    return ok && bytes == strlen(s);
}

static int print_token(void) {
    HANDLE token;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return failure("OpenProcessToken");
    DWORD app, bytes;
    BYTE buffer[1024];
    if (!GetTokenInformation(token, TokenIsAppContainer, &app, sizeof(app), &bytes)) return failure("TokenIsAppContainer");
    if (!GetTokenInformation(token, TokenCapabilities, buffer, sizeof(buffer), &bytes)) return failure("TokenCapabilities");
    printf("app=%lu capabilities=%lu\n", app, ((TOKEN_GROUPS*)buffer)->GroupCount);
    PROCESS_MITIGATION_CHILD_PROCESS_POLICY children = {0};
    if (GetProcessMitigationPolicy(GetCurrentProcess(), ProcessChildProcessPolicy, &children, sizeof(children)))
        printf("childPolicy=%lu\n", children.Flags);
    CloseHandle(token);
    return 0;
}

static int connect_fixture(const wchar_t *port) {
    WSADATA data;
    int error = WSAStartup(MAKEWORD(2,2), &data);
    if (error) { printf("winsockInit=%d\n", error); return 0; }
    SOCKET sock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (sock == INVALID_SOCKET) { printf("socketError=%d\n", WSAGetLastError()); return 0; }
    struct sockaddr_in listener = {0};
    listener.sin_family = AF_INET;
    listener.sin_port = htons((unsigned short)_wtoi(port));
    listener.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(sock, (struct sockaddr*)&listener, sizeof(listener)) == 0) puts("connected");
    else printf("connectError=%d\n", WSAGetLastError());
    closesocket(sock); WSACleanup();
    return 0;
}

static int check_files(const wchar_t *readable, const wchar_t *host_only) {
    HANDLE input = CreateFileW(readable, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, 0, NULL);
    if (input == INVALID_HANDLE_VALUE) return failure("read fixture");
    DWORD size;
    char buf[8] = {0};
    BOOL ok = ReadFile(input, buf, sizeof(buf)-1, &size, NULL);
    if (!ok) return failure("ReadFile fixture");
    CloseHandle(input);
    if (size != 5 || memcmp(buf, "input", 5) != 0) { fprintf(stderr, "Unexpected fixture bytes (%lu)\n", size); return 41; }
    if (marker(readable, "bad") || GetLastError() != ERROR_ACCESS_DENIED) return 42;
    input = CreateFileW(host_only, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, 0, NULL);
    if (input != INVALID_HANDLE_VALUE || GetLastError() != ERROR_ACCESS_DENIED) return 43;
    if (!marker(L"result.txt", "written")) return failure("write relative fixture");
    puts("authorizedRead readonlyDenied privateDenied cwdWrite");
    return 0;
}

static int tree(const wchar_t *mode) {
    char pid[32];
    sprintf(pid, "%lu", GetCurrentProcessId());
    if (!marker(L"root.pid", pid)) return failure("root marker");
    wchar_t exe[MAX_PATH], command[2 * MAX_PATH];
    if (!GetModuleFileNameW(NULL, exe, MAX_PATH)) return failure("GetModuleFileNameW");
    swprintf(command, 2 * MAX_PATH, L"\"%ls\" leaf", exe);
    STARTUPINFOW startup = {sizeof(STARTUPINFOW)};
    PROCESS_INFORMATION child = {0};
    if (!CreateProcessW(exe, command, NULL, NULL, FALSE, 0, NULL, NULL, &startup, &child))
        return failure("CreateProcessW leaf");
    CloseHandle(child.hThread);
    if (wcscmp(mode, L"finish") == 0) {
        for (int n = 0; n < 250 && GetFileAttributesW(L"leaf.pid") == INVALID_FILE_ATTRIBUTES; n++) Sleep(20);
    } else WaitForSingleObject(child.hProcess, 20000);
    CloseHandle(child.hProcess);
    return 0;
}

int wmain(int argc, wchar_t **argv) {
    if (argc == 3 && wcscmp(argv[1], L"network") == 0) return connect_fixture(argv[2]);
    if (argc == 4 && wcscmp(argv[1], L"files") == 0) {
        if (print_token()) return 91;
        return check_files(argv[2], argv[3]);
    }
    if (argc == 3 && wcscmp(argv[1], L"tree") == 0) return tree(argv[2]);
    if (argc == 2 && wcscmp(argv[1], L"leaf") == 0) {
        char pid[32];
        sprintf(pid, "%lu", GetCurrentProcessId());
        if (!marker(L"leaf.pid", pid)) return failure("leaf marker");
        Sleep(20000);
        return marker(L"late.txt", "late") ? 0 : 44;
    }
    return 64;
}
