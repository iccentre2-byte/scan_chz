#include <jni.h>
#include <android/bitmap.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

#include "ReadBarcode.h"

namespace {

ZXing::ImageView cameraView(JNIEnv* env, jobject buffer, jint rowStride, jint pixelStride,
                            jint left, jint top, jint width, jint height, jint rotation)
{
    auto* pixels = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (!pixels || width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || left < 0 || top < 0)
        return {};
    const auto offset = int64_t(top) * rowStride + int64_t(left) * pixelStride;
    const auto last = offset + int64_t(height - 1) * rowStride + int64_t(width - 1) * pixelStride;
    if (last >= capacity)
        return {};
    return ZXing::ImageView(pixels + offset, width, height, ZXing::ImageFormat::Lum, rowStride, pixelStride)
            .rotated(rotation);
}

ZXing::ReaderOptions options(bool detail, bool profileFormats = false)
{
    using ZXing::BarcodeFormat;
    auto formats = ZXing::BarcodeFormats(BarcodeFormat::DataMatrix);
    if (profileFormats)
        formats = BarcodeFormat::DataMatrix | BarcodeFormat::QRCode | BarcodeFormat::EAN8 | BarcodeFormat::EAN13 |
                  BarcodeFormat::UPCA | BarcodeFormat::ITF | BarcodeFormat::Code128;
    return ZXing::ReaderOptions()
        .setFormats(formats)
        .setTryHarder(true)
        .setTryRotate(true)
        .setTryInvert(true)
        .setTryDownscale(!detail)
        .setTryDenoise(detail)
        .setMaxNumberOfSymbols(96)
        .setReturnErrors(true);
}

jbyteArray payload(JNIEnv* env, const ZXing::Barcode& barcode)
{
    if (!barcode.isValid() || barcode.bytes().empty() || barcode.bytes().size() > 512)
        return nullptr;
    const auto count = static_cast<jsize>(barcode.bytes().size());
    jbyteArray result = env->NewByteArray(count);
    if (result)
        env->SetByteArrayRegion(result, 0, count, reinterpret_cast<const jbyte*>(barcode.bytes().data()));
    return result;
}

constexpr int PATCH_SIZE = 256;
constexpr int BORDER = 16;

uint8_t interpolate(const ZXing::ImageView& view, float x, float y)
{
    if (!std::isfinite(x) || !std::isfinite(y) || x < 0 || y < 0 || x >= view.width() - 1 || y >= view.height() - 1)
        return 255;
    const int ix = static_cast<int>(x);
    const int iy = static_cast<int>(y);
    const float dx = x - ix;
    const float dy = y - iy;
    const float top = *view.data(ix, iy) * (1 - dx) + *view.data(ix + 1, iy) * dx;
    const float bottom = *view.data(ix, iy + 1) * (1 - dx) + *view.data(ix + 1, iy + 1) * dx;
    return static_cast<uint8_t>(std::lround(top * (1 - dy) + bottom * dy));
}

// Map the decoder's four corners back into a uniformly sampled patch with a quiet border.
// Stretch the useful luminance range so faint ink is distinguishable from its background.
std::vector<uint8_t> normalize(const ZXing::ImageView& image, const std::array<jfloat, 9>& transform)
{
    std::vector<uint8_t> patch(PATCH_SIZE * PATCH_SIZE, 255);
    std::array<int, 256> histogram{};
    for (int y = BORDER; y < PATCH_SIZE - BORDER; ++y) {
        for (int x = BORDER; x < PATCH_SIZE - BORDER; ++x) {
            const float scale = transform[6] * x + transform[7] * y + transform[8];
            if (std::abs(scale) < 1e-5f)
                continue;
            const float sx = (transform[0] * x + transform[1] * y + transform[2]) / scale;
            const float sy = (transform[3] * x + transform[4] * y + transform[5]) / scale;
            const uint8_t value = interpolate(image, sx, sy);
            patch[y * PATCH_SIZE + x] = value;
            ++histogram[value];
        }
    }
    const int tail = (PATCH_SIZE - 2 * BORDER) * (PATCH_SIZE - 2 * BORDER) / 20;
    int low = 0;
    int high = 255;
    for (int count = 0; count < tail && low < 255; ++low)
        count += histogram[low];
    for (int count = 0; count < tail && high > 0; --high)
        count += histogram[high];
    low = std::max(0, low - 1);
    high = std::min(255, high + 1);
    if (high - low >= 10) {
        for (auto& sample : patch)
            sample = static_cast<uint8_t>(std::clamp((sample - low) * 255 / (high - low), 0, 255));
    }
    return patch;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_tsd_czsetcollector_NativeDataMatrix_copyLuminance(JNIEnv* env, jobject, jobject bitmap, jobject buffer,
    jint left, jint top, jint width, jint height)
{
    AndroidBitmapInfo info{};
    auto* output = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!output || left < 0 || top < 0 || width <= 0 || height <= 0 ||
        int64_t(width) * height > env->GetDirectBufferCapacity(buffer) ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        int64_t(left) + width > info.width || int64_t(top) + height > info.height)
        return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return JNI_FALSE;
    for (int y = 0; y < height; ++y) {
        const auto* source = static_cast<const uint8_t*>(pixels) + int64_t(top + y) * info.stride + left * 4;
        for (int x = 0; x < width; ++x, source += 4)
            *output++ = static_cast<uint8_t>((77 * source[0] + 150 * source[1] + 29 * source[2] + 128) >> 8);
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_tsd_czsetcollector_NativeDataMatrix_readWindow(JNIEnv* env, jobject, jobject buffer,
    jint rowStride, jint pixelStride, jint left, jint top, jint width, jint height, jint rotation,
    jboolean detail, jboolean profileFormats)
{
    jclass type = env->FindClass("com/tsd/czsetcollector/NativeMatrixResult");
    if (!type)
        return nullptr;
    jmethodID init = env->GetMethodID(type, "<init>", "([F[B)V");
    if (!init)
        return nullptr;
    try {
        auto view = cameraView(env, buffer, rowStride, pixelStride, left, top, width, height, rotation);
        if (!view.width() || !view.height())
            return env->NewObjectArray(0, type, nullptr);
        auto decoded = ZXing::ReadBarcodes(view, options(detail, profileFormats));
        jobjectArray values = env->NewObjectArray(static_cast<jsize>(decoded.size()), type, nullptr);
        if (!values)
            return nullptr;
        for (jsize index = 0; index < static_cast<jsize>(decoded.size()); ++index) {
            const auto& item = decoded[index];
            const auto& position = item.position();
            jfloat corners[8];
            for (int p = 0; p < 4; ++p) {
                corners[p * 2] = static_cast<jfloat>(position[p].x);
                corners[p * 2 + 1] = static_cast<jfloat>(position[p].y);
            }
            jfloatArray boundary = env->NewFloatArray(8);
            if (!boundary)
                return nullptr;
            env->SetFloatArrayRegion(boundary, 0, 8, corners);
            jbyteArray bytes = payload(env, item);
            jobject result = env->NewObject(type, init, boundary, bytes);
            if (result)
                env->SetObjectArrayElement(values, index, result);
            env->DeleteLocalRef(boundary);
            if (bytes) env->DeleteLocalRef(bytes);
            if (result) env->DeleteLocalRef(result);
            if (env->ExceptionCheck())
                return nullptr;
        }
        return values;
    } catch (...) {
        return env->NewObjectArray(0, type, nullptr);
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_tsd_czsetcollector_NativeDataMatrix_readRectified(JNIEnv* env, jobject, jobject buffer,
    jint rowStride, jint pixelStride, jint left, jint top, jint width, jint height, jint rotation, jfloatArray matrix)
{
    if (!matrix || env->GetArrayLength(matrix) != 9)
        return nullptr;
    try {
        auto view = cameraView(env, buffer, rowStride, pixelStride, left, top, width, height, rotation);
        if (!view.width() || !view.height())
            return nullptr;
        std::array<jfloat, 9> transform{};
        env->GetFloatArrayRegion(matrix, 0, 9, transform.data());
        auto patch = normalize(view, transform);
        const ZXing::ImageView square(patch.data(), PATCH_SIZE, PATCH_SIZE, ZXing::ImageFormat::Lum);
        auto reader = options(true).setReturnErrors(false).setMaxNumberOfSymbols(2);
        auto sorted = ZXing::ReadBarcodes(square, reader);
        if (sorted.empty()) {
            reader.setBinarizer(ZXing::Binarizer::GlobalHistogram);
            sorted = ZXing::ReadBarcodes(square, reader);
        }
        return sorted.size() == 1 ? payload(env, sorted.front()) : nullptr;
    } catch (...) {
        return nullptr;
    }
}
