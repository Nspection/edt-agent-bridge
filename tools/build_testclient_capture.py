"""Build the window-only Windows Graphics Capture helper for the core bundle."""
import os
from pathlib import Path
import shutil
import subprocess

HELPER = "testclient-capture-wgc.exe"


def build_capture_helper(source, output):
    vs_roots = [
        Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Microsoft Visual Studio",
        Path(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)")) / "Microsoft Visual Studio",
    ]
    compilers = [
        candidate
        for root in vs_roots
        for candidate in root.glob("*/*/VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe")
    ]
    on_path = shutil.which("cl.exe")
    if on_path and Path(on_path).parent.name.lower() == "x64":
        compilers.append(Path(on_path))
    if not compilers:
        raise RuntimeError("Install the Visual Studio MSVC x64 build tools to build the TestClient capture helper")
    compiler = max(compilers, key=lambda path: tuple(map(int, path.parents[3].name.split("."))))
    msvc = compiler.parents[3]

    kits = Path(os.environ.get("WindowsSdkDir") or (
        Path(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)")) / "Windows Kits/10"))
    versions = [
        path for path in (kits / "Include").glob("10.*")
        if (path / "cppwinrt/winrt/Windows.Graphics.Capture.h").is_file()
        and (path / "um/windows.graphics.capture.interop.h").is_file()
        and (kits / "Lib" / path.name / "um/x64/runtimeobject.lib").is_file()
    ]
    if not versions:
        raise RuntimeError("Install the Windows SDK with C++/WinRT and the x64 Windows libraries")
    sdk = max(versions, key=lambda path: tuple(map(int, path.name.split("."))))
    libraries = kits / "Lib" / sdk.name
    target = output / HELPER

    mode = ["/std:c++17", "/await", "/D_SILENCE_EXPERIMENTAL_COROUTINE_DEPRECATION_WARNINGS"] if int(sdk.name.split(".")[2]) <= 19041 else ["/std:c++20"]
    command = [
        str(compiler), "/nologo", *mode, "/O2", "/MT", "/EHsc", "/utf-8", "/DNOMINMAX",
        "/I" + str(msvc / "include"),
        *("/I" + str(sdk / folder) for folder in ("ucrt", "shared", "um", "winrt", "cppwinrt")),
        str(source), "/Fo" + str(output / "testclient-capture-wgc.obj"), "/Fe" + str(target),
        "/link", "/LIBPATH:" + str(msvc / "lib/x64"),
        *("/LIBPATH:" + str(libraries / folder / "x64") for folder in ("ucrt", "um")),
        "d3d11.lib", "dxgi.lib", "runtimeobject.lib", "ole32.lib", "oleaut32.lib", "user32.lib",
    ]
    subprocess.run(command, check=True, cwd=output)
    return target
