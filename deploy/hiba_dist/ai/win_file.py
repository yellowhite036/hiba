"""Windows 專用：安全地開啟檔案（files_mcp.py、hiba_link.py 使用）。"""
import ctypes, msvcrt, os
from ctypes import wintypes as w

K = ctypes.WinDLL("kernel32", use_last_error=True)
K.CreateFileW.argtypes = [w.LPCWSTR, w.DWORD, w.DWORD, w.LPVOID, w.DWORD, w.DWORD, w.HANDLE]
K.CreateFileW.restype = w.HANDLE
K.GetFinalPathNameByHandleW.argtypes = [w.HANDLE, w.LPWSTR, w.DWORD, w.DWORD]
K.GetFileType.argtypes = K.CloseHandle.argtypes = [w.HANDLE]
READ, SHARE_ALL, OPEN_EXISTING, NO_FOLLOW, DISK = 0x80000000, 7, 3, 0x00200000, 1


def _handle(path):
    h = K.CreateFileW(path, READ, SHARE_ALL, None, OPEN_EXISTING, NO_FOLLOW, None)
    if h == w.HANDLE(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    return h


def _file(h):
    try:
        fd = msvcrt.open_osfhandle(h, os.O_RDONLY)
    except OSError:
        K.CloseHandle(h)
        raise
    return os.fdopen(fd, "rb")


def open_shared(path):
    """讀取時不妨礙別的程式改名或刪除它"""
    return _file(_handle(path))


def open_exact(path):
    """開啟後再確認真的就是這個路徑：中間任何一層是捷徑或連結都拒絕"""
    h = _handle(path)
    buf = ctypes.create_unicode_buffer(32768)
    n = K.GetFinalPathNameByHandleW(h, buf, len(buf), 0)
    real = buf.value[4:] if buf.value.startswith("\\\\?\\") else buf.value
    if K.GetFileType(h) != DISK or not 0 < n < len(buf) or real.casefold() != path.casefold():
        K.CloseHandle(h)
        raise PermissionError(path)
    return _file(h)


def hidden(name, st):
    """隱藏檔、系統檔、Office 開啟中的暫存檔、連結"""
    return name.startswith("~$") or bool(st.st_file_attributes & (0x2 | 0x4 | 0x400))


def linked(path):
    """捷徑資料夾（junction、symlink）：不進去列檔案"""
    try:
        return bool(os.lstat(path).st_file_attributes & 0x400)
    except OSError:
        return True
