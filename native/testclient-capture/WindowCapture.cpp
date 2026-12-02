// SPDX-License-Identifier: AGPL-3.0-only
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <d3d11.h>
#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>

#include <array>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cwchar>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <limits>
#include <stdexcept>
#include <vector>

namespace {

namespace Capture = winrt::Windows::Graphics::Capture;
namespace DirectX = winrt::Windows::Graphics::DirectX;
namespace D3D = DirectX::Direct3D11;
using TextureAccess = ::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess;
using Clock = std::chrono::steady_clock;

unsigned long long Parse(const wchar_t* value) {
    wchar_t* end = nullptr;
    errno = 0;
    if (*value < L'0' || *value > L'9') throw std::runtime_error("Bad numeric argument");
    const auto result = std::wcstoull(value, &end, 0);
    if (errno != 0 || end == value || *end != L'\0' || result == 0)
        throw std::runtime_error("Bad numeric argument");
    return result;
}

void VerifyWindow(HWND window, DWORD pid, std::uint64_t createdMillis) {
    DWORD owner = 0;
    if (!GetWindowThreadProcessId(window, &owner) || owner != pid || !IsWindowVisible(window) ||
        IsIconic(window) || GetAncestor(window, GA_ROOT) != window)
        throw std::runtime_error("Target window changed or is minimized");

    HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (process == nullptr) winrt::throw_last_error();
    std::array<wchar_t, 32768> image{};
    DWORD length = static_cast<DWORD>(image.size());
    const BOOL queried = QueryFullProcessImageNameW(process, 0, image.data(), &length);
    const DWORD error = GetLastError();
    FILETIME creation{}, exit{}, kernel{}, user{};
    const BOOL hasTimes = GetProcessTimes(process, &creation, &exit, &kernel, &user);
    CloseHandle(process);
    if (!queried) winrt::throw_hresult(HRESULT_FROM_WIN32(error));
    const auto fileTime = (static_cast<std::uint64_t>(creation.dwHighDateTime) << 32) |
                          creation.dwLowDateTime;
    if (!hasTimes || fileTime / 10000 != createdMillis)
        throw std::runtime_error("Target process creation time changed");
    const wchar_t* name = std::wcsrchr(image.data(), L'\\');
    if (name == nullptr || (_wcsicmp(name + 1, L"1cv8c.exe") != 0 &&
                            _wcsicmp(name + 1, L"1cv8.exe") != 0))
        throw std::runtime_error("Target is not a supported 1C client");
}

struct Pixels {
    UINT width;
    UINT height;
    std::vector<BYTE> bytes;
};

Pixels Grab(HWND window) {
    winrt::com_ptr<ID3D11Device> device;
    winrt::com_ptr<ID3D11DeviceContext> context;
    winrt::check_hresult(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr,
        D3D11_CREATE_DEVICE_BGRA_SUPPORT, nullptr, 0, D3D11_SDK_VERSION,
        device.put(), nullptr, context.put()));
    const auto dxgi = device.as<IDXGIDevice>();
    winrt::com_ptr<::IInspectable> inspectable;
    winrt::check_hresult(CreateDirect3D11DeviceFromDXGIDevice(dxgi.get(), inspectable.put()));
    const auto captureDevice = inspectable.as<D3D::IDirect3DDevice>();

    const auto factory = winrt::get_activation_factory<Capture::GraphicsCaptureItem,
                                                        IGraphicsCaptureItemInterop>();
    Capture::GraphicsCaptureItem item{nullptr};
    winrt::check_hresult(factory->CreateForWindow(window,
        winrt::guid_of<Capture::GraphicsCaptureItem>(), winrt::put_abi(item)));
    const auto size = item.Size();
    if (size.Width < 1 || size.Height < 1 || size.Width > 6000 || size.Height > 6000 ||
        static_cast<std::int64_t>(size.Width) * size.Height > 16000000)
        throw std::runtime_error("Unsupported target dimensions");

    const auto pool = Capture::Direct3D11CaptureFramePool::CreateFreeThreaded(
        captureDevice, DirectX::DirectXPixelFormat::B8G8R8A8UIntNormalized, 2, size);
    const auto session = pool.CreateCaptureSession(item);
    session.IsCursorCaptureEnabled(false);
    session.StartCapture();

    const auto deadline = Clock::now() + std::chrono::seconds(3);
    Capture::Direct3D11CaptureFrame frame{nullptr};
    while (!(frame = pool.TryGetNextFrame()) && Clock::now() < deadline) Sleep(10);
    if (!frame) throw std::runtime_error("No capture frame arrived within three seconds");
    const auto content = frame.ContentSize();
    if (content.Width != size.Width || content.Height != size.Height)
        throw std::runtime_error("Target window resized during capture");

    const auto access = frame.Surface().as<TextureAccess>();
    winrt::com_ptr<ID3D11Texture2D> texture;
    winrt::check_hresult(access->GetInterface(__uuidof(ID3D11Texture2D), texture.put_void()));
    D3D11_TEXTURE2D_DESC desc{};
    texture->GetDesc(&desc);
    if (desc.Width < static_cast<UINT>(content.Width) ||
        desc.Height < static_cast<UINT>(content.Height) ||
        desc.Format != DXGI_FORMAT_B8G8R8A8_UNORM)
        throw std::runtime_error("Unexpected capture texture dimensions or format");
    desc.Usage = D3D11_USAGE_STAGING;
    desc.BindFlags = 0;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    desc.MiscFlags = 0;
    winrt::com_ptr<ID3D11Texture2D> staging;
    winrt::check_hresult(device->CreateTexture2D(&desc, nullptr, staging.put()));
    context->CopyResource(staging.get(), texture.get());

    const UINT width = static_cast<UINT>(content.Width);
    const UINT height = static_cast<UINT>(content.Height);
    const UINT stride = width * 4;
    Pixels pixels{width, height, std::vector<BYTE>(static_cast<size_t>(stride) * height)};
    D3D11_MAPPED_SUBRESOURCE mapped{};
    winrt::check_hresult(context->Map(staging.get(), 0, D3D11_MAP_READ, 0, &mapped));
    const auto* source = static_cast<const BYTE*>(mapped.pData);
    for (UINT row = 0; row < height; ++row)
        std::memcpy(pixels.bytes.data() + static_cast<size_t>(stride) * row,
                    source + static_cast<size_t>(mapped.RowPitch) * row, stride);
    context->Unmap(staging.get(), 0);

    frame.Close();
    session.Close();
    pool.Close();
    return pixels;
}

void WriteFrame(const wchar_t* path, const Pixels& pixels) {
    const std::array<std::uint32_t, 3> header{0x31434757, pixels.width, pixels.height};
    std::ofstream stream(std::filesystem::path(path), std::ios::binary);
    stream.write(reinterpret_cast<const char*>(header.data()), sizeof(header));
    stream.write(reinterpret_cast<const char*>(pixels.bytes.data()),
                 static_cast<std::streamsize>(pixels.bytes.size()));
    stream.close();
    if (!stream) throw std::runtime_error("Could not write capture frame");
}

}  // namespace

int wmain(int argc, wchar_t** argv) {
    try {
        if (argc != 5) throw std::runtime_error("Usage: testclient-capture-wgc PID HWND BIRTH_MS FRAME");
        const auto requestedPid = Parse(argv[1]);
        if (requestedPid > (std::numeric_limits<DWORD>::max)())
            throw std::runtime_error("PID is out of range");
        const auto pid = static_cast<DWORD>(requestedPid);
        const auto window = reinterpret_cast<HWND>(static_cast<UINT_PTR>(Parse(argv[2])));
        const auto createdMillis = Parse(argv[3]);
        if (GetFileAttributesW(argv[4]) != INVALID_FILE_ATTRIBUTES)
            throw std::runtime_error("Output file already exists");

        winrt::init_apartment();
        if (!Capture::GraphicsCaptureSession::IsSupported()) return 2;
        VerifyWindow(window, pid, createdMillis);
        const auto pixels = Grab(window);
        VerifyWindow(window, pid, createdMillis);
        WriteFrame(argv[4], pixels);
        return 0;
    } catch (const winrt::hresult_error& ex) {
        std::fprintf(stderr, "Capture HRESULT 0x%08x: %s\n",
                     static_cast<unsigned int>(ex.code().value),
                     winrt::to_string(ex.message()).c_str());
        return 1;
    } catch (const std::exception& ex) {
        std::fprintf(stderr, "%s\n", ex.what());
        return 1;
    }
}
