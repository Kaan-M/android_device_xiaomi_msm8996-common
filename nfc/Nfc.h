#pragma once

#include <aidl/android/hardware/nfc/BnNfc.h>
#include <aidl/android/hardware/nfc/INfcClientCallback.h>
#include <aidl/android/hardware/nfc/NfcCloseType.h>
#include <aidl/android/hardware/nfc/NfcConfig.h>
#include <aidl/android/hardware/nfc/NfcEvent.h>
#include <aidl/android/hardware/nfc/NfcStatus.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

namespace aidl::android::hardware::nfc {

class Nfc : public BnNfc {
  public:
    Nfc();
    ~Nfc() override;

    ndk::ScopedAStatus open(const std::shared_ptr<INfcClientCallback>& clientCallback) override;
    ndk::ScopedAStatus close(NfcCloseType type) override;
    ndk::ScopedAStatus coreInitialized() override;
    ndk::ScopedAStatus factoryReset() override;
    ndk::ScopedAStatus getConfig(NfcConfig* _aidl_return) override;
    ndk::ScopedAStatus powerCycle() override;
    ndk::ScopedAStatus preDiscover() override;
    ndk::ScopedAStatus write(const std::vector<uint8_t>& data, int32_t* _aidl_return) override;
    ndk::ScopedAStatus setEnableVerboseLogging(bool enable) override;
    ndk::ScopedAStatus isVerboseLoggingEnabled(bool* _aidl_return) override;
    ndk::ScopedAStatus controlGranted(NfcStatus* _aidl_return) override;

  private:
    void readerLoop();
    void stopReaderLocked();
    bool setPower(unsigned int level);
    bool sendInternalCommand(const std::vector<uint8_t>& cmd, int timeoutMs);
    void applyVendorConfig();

    std::mutex mStateMutex;
    std::mutex mCallbackMutex;
    std::mutex mWriteMutex;
    std::shared_ptr<INfcClientCallback> mCallback;
    int mDevFd{-1};
    std::atomic<bool> mRunning{false};
    std::atomic<bool> mVerbose{false};
    std::thread mReaderThread;
    std::mutex mReaderExitMutex;
    std::condition_variable mReaderExitCv;
    bool mReaderExited{true};

    // Internal sync for vendor init commands sent during coreInitialized()
    std::mutex mInternalMutex;
    std::condition_variable mInternalCv;
    bool mWaitingInternalRsp{false};
    uint8_t mExpectedRspGidOid[2]{0, 0};
    bool mInternalRspReceived{false};
};

}  // namespace aidl::android::hardware::nfc
