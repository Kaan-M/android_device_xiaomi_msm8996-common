#define LOG_TAG "android.hardware.nfc-service.pn548"

#include "Nfc.h"

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/strings.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <chrono>
#include <map>
#include <string>

namespace aidl::android::hardware::nfc {

namespace {

constexpr const char* kNfcDevNode = "/dev/pn548";
constexpr const char* kVendorNxpConf = "/vendor/etc/libnfc-nxp.conf";

#define PN544_MAGIC 0xE9
#define PN544_SET_PWR _IOW(PN544_MAGIC, 0x01, unsigned int)
constexpr unsigned int kPwrOff = 0;
constexpr unsigned int kPwrOn = 1;
constexpr unsigned int kPwrCancelRead = 3;

bool readExact(int fd, uint8_t* buf, size_t len, const std::atomic<bool>& running) {
    size_t offset = 0;
    while (offset < len) {
        if (!running.load()) {
            return false;
        }
        ssize_t n = TEMP_FAILURE_RETRY(read(fd, buf + offset, len - offset));
        if (n <= 0) {
            return false;
        }
        offset += static_cast<size_t>(n);
    }
    return true;
}

std::map<std::string, std::vector<uint8_t>> parseHexBlocks(const std::string& path) {
    std::map<std::string, std::vector<uint8_t>> blocks;
    std::string content;
    if (!::android::base::ReadFileToString(path, &content)) {
        return blocks;
    }

    size_t pos = 0;
    while (pos < content.size()) {
        size_t lineEnd = content.find('\n', pos);
        if (lineEnd == std::string::npos) lineEnd = content.size();
        std::string line = ::android::base::Trim(content.substr(pos, lineEnd - pos));
        pos = lineEnd + 1;

        if (line.empty() || line[0] == '#') continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos) continue;

        std::string key = ::android::base::Trim(line.substr(0, eq));
        std::string val = ::android::base::Trim(line.substr(eq + 1));
        if (val.empty() || val[0] != '{') continue;

        while (val.find('}') == std::string::npos && pos < content.size()) {
            size_t nextEnd = content.find('\n', pos);
            if (nextEnd == std::string::npos) nextEnd = content.size();
            std::string cont = ::android::base::Trim(content.substr(pos, nextEnd - pos));
            pos = nextEnd + 1;
            if (!cont.empty() && cont[0] != '#') {
                val += " " + cont;
            }
        }

        size_t openBrace = val.find('{');
        size_t closeBrace = val.find('}');
        if (openBrace == std::string::npos || closeBrace == std::string::npos ||
            closeBrace <= openBrace) {
            continue;
        }

        std::string inner = val.substr(openBrace + 1, closeBrace - openBrace - 1);
        std::vector<uint8_t> bytes;
        for (const auto& token : ::android::base::Split(inner, ",")) {
            std::string t = ::android::base::Trim(token);
            if (t.empty()) continue;
            char* endptr = nullptr;
            unsigned long v = strtoul(t.c_str(), &endptr, 16);
            if (endptr != t.c_str() && v <= 0xFF) {
                bytes.push_back(static_cast<uint8_t>(v));
            }
        }
        if (!bytes.empty()) {
            blocks[key] = std::move(bytes);
        }
    }
    return blocks;
}

}  // namespace

Nfc::Nfc() = default;

Nfc::~Nfc() {
    std::lock_guard<std::mutex> lock(mStateMutex);
    stopReaderLocked();
}

bool Nfc::setPower(unsigned int level) {
    if (mDevFd < 0) return false;
    int rc = ioctl(mDevFd, PN544_SET_PWR, level);
    if (rc < 0) {
        LOG(ERROR) << "PN544_SET_PWR(" << level << ") failed: " << strerror(errno);
        return false;
    }
    return true;
}

void Nfc::stopReaderLocked() {
    mRunning = false;
    if (mReaderThread.joinable()) {
        // /dev/pn548 does not implement fops.poll; readerLoop() blocks inside pn548_dev_read().
        // Wake it via kernel PN548_SET_PWR(3) cancel_read ioctl, retrying briefly in case the
        // first ioctl raced before pn548_dev_read() entered wait_event_interruptible().
        std::unique_lock<std::mutex> rlock(mReaderExitMutex);
        for (int attempt = 0; attempt < 200 && !mReaderExited; ++attempt) {
            rlock.unlock();
            if (mDevFd >= 0) {
                ioctl(mDevFd, PN544_SET_PWR, kPwrCancelRead);
            }
            rlock.lock();
            if (mReaderExitCv.wait_for(rlock, std::chrono::milliseconds(10),
                                       [this] { return mReaderExited; })) {
                break;
            }
        }
        rlock.unlock();
        mReaderThread.join();
    }
    if (mDevFd >= 0) {
        setPower(kPwrOff);
        ::close(mDevFd);
        mDevFd = -1;
    }
}

void Nfc::readerLoop() {
    struct ExitGuard {
        Nfc* self;
        ~ExitGuard() {
            {
                std::lock_guard<std::mutex> lock(self->mReaderExitMutex);
                self->mReaderExited = true;
            }
            self->mReaderExitCv.notify_all();
        }
    } exitGuard{this};

    while (mRunning.load()) {
        uint8_t hdr[3] = {0};
        if (!readExact(mDevFd, hdr, sizeof(hdr), mRunning)) {
            if (!mRunning.load()) {
                break;
            }
            LOG(WARNING) << "Failed reading NCI header: " << strerror(errno);
            usleep(10000);
            continue;
        }

        uint8_t payloadLen = hdr[2];
        std::vector<uint8_t> pkt(3 + payloadLen);
        memcpy(pkt.data(), hdr, 3);
        if (payloadLen > 0 && !readExact(mDevFd, pkt.data() + 3, payloadLen, mRunning)) {
            if (!mRunning.load()) {
                break;
            }
            LOG(WARNING) << "Failed reading NCI payload (" << (int)payloadLen << "B)";
            continue;
        }

        {
            std::lock_guard<std::mutex> ilock(mInternalMutex);
            if (mWaitingInternalRsp && pkt.size() >= 3 &&
                pkt[0] == mExpectedRspGidOid[0] && pkt[1] == mExpectedRspGidOid[1]) {
                mInternalRspReceived = true;
                mWaitingInternalRsp = false;
                mInternalCv.notify_all();
                continue;
            }
        }

        std::shared_ptr<INfcClientCallback> cb;
        {
            std::lock_guard<std::mutex> lock(mCallbackMutex);
            cb = mCallback;
        }
        if (cb != nullptr) {
            auto status = cb->sendData(pkt);
            if (!status.isOk()) {
                LOG(WARNING) << "sendData callback failed: " << status.getDescription();
            }
        }
    }
}

bool Nfc::sendInternalCommand(const std::vector<uint8_t>& cmd, int timeoutMs) {
    if (cmd.size() < 3 || mDevFd < 0) return false;

    {
        std::lock_guard<std::mutex> ilock(mInternalMutex);
        mExpectedRspGidOid[0] = static_cast<uint8_t>((cmd[0] & 0x0F) | 0x40);
        mExpectedRspGidOid[1] = cmd[1];
        mInternalRspReceived = false;
        mWaitingInternalRsp = true;
    }

    {
        std::lock_guard<std::mutex> wlock(mWriteMutex);
        ssize_t w = TEMP_FAILURE_RETRY(::write(mDevFd, cmd.data(), cmd.size()));
        if (w != static_cast<ssize_t>(cmd.size())) {
            std::lock_guard<std::mutex> ilock(mInternalMutex);
            mWaitingInternalRsp = false;
            return false;
        }
    }

    std::unique_lock<std::mutex> ilock(mInternalMutex);
    bool got = mInternalCv.wait_for(ilock, std::chrono::milliseconds(timeoutMs),
                                    [this] { return mInternalRspReceived; });
    mWaitingInternalRsp = false;
    return got;
}

void Nfc::applyVendorConfig() {
    auto blocks = parseHexBlocks(kVendorNxpConf);
    if (blocks.empty()) {
        LOG(INFO) << "No vendor NXP config blocks loaded from " << kVendorNxpConf;
        return;
    }

    static const char* kKeys[] = {
            "NXP_ACT_PROP_EXTN",
            "NXP_NFC_PROFILE_EXTN",
            "NXP_EXT_TVDD_CFG_2",
            "NXP_CORE_CONF_EXTN",
            "NXP_CORE_CONF",
            "NXP_RF_CONF_BLK_1",
            "NXP_RF_CONF_BLK_2",
            "NXP_RF_CONF_BLK_3",
            "NXP_RF_CONF_BLK_4",
    };

    for (const char* key : kKeys) {
        auto it = blocks.find(key);
        if (it == blocks.end()) continue;
        bool ok = sendInternalCommand(it->second, 500);
        LOG(INFO) << "Applied " << key << " (" << it->second.size() << "B): "
                  << (ok ? "OK" : "TIMEOUT");
    }
}

ndk::ScopedAStatus Nfc::open(const std::shared_ptr<INfcClientCallback>& clientCallback) {
    if (clientCallback == nullptr) {
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }

    std::shared_ptr<INfcClientCallback> cb;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);
        {
            std::lock_guard<std::mutex> cblock(mCallbackMutex);
            mCallback = nullptr;
        }
        stopReaderLocked();

        mDevFd = ::open(kNfcDevNode, O_RDWR);
        if (mDevFd < 0) {
            LOG(ERROR) << "Failed to open " << kNfcDevNode << ": " << strerror(errno);
            return ndk::ScopedAStatus::fromServiceSpecificError(
                    static_cast<int32_t>(NfcStatus::FAILED));
        }

        setPower(kPwrOff);
        usleep(20000);
        setPower(kPwrOn);
        usleep(30000);

        {
            std::lock_guard<std::mutex> cblock(mCallbackMutex);
            mCallback = clientCallback;
            cb = mCallback;
        }
        {
            std::lock_guard<std::mutex> rlock(mReaderExitMutex);
            mReaderExited = false;
        }
        mRunning = true;
        mReaderThread = std::thread(&Nfc::readerLoop, this);
    }

    LOG(INFO) << "PN548 NFC HAL opened";
    cb->sendEvent(NfcEvent::OPEN_CPLT, NfcStatus::OK);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::close(NfcCloseType /*type*/) {
    std::shared_ptr<INfcClientCallback> cb;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);
        {
            std::lock_guard<std::mutex> cblock(mCallbackMutex);
            if (mCallback == nullptr) {
                return ndk::ScopedAStatus::fromServiceSpecificError(
                        static_cast<int32_t>(NfcStatus::FAILED));
            }
            cb = mCallback;
            mCallback = nullptr;
        }
        stopReaderLocked();
    }

    LOG(INFO) << "PN548 NFC HAL closed";
    cb->sendEvent(NfcEvent::CLOSE_CPLT, NfcStatus::OK);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::coreInitialized() {
    std::shared_ptr<INfcClientCallback> cb;
    {
        std::lock_guard<std::mutex> lock(mCallbackMutex);
        cb = mCallback;
    }
    if (cb == nullptr) {
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }

    applyVendorConfig();
    cb->sendEvent(NfcEvent::POST_INIT_CPLT, NfcStatus::OK);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::factoryReset() {
    LOG(INFO) << "factoryReset";
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::getConfig(NfcConfig* _aidl_return) {
    if (_aidl_return == nullptr) {
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }

    NfcConfig cfg;
    cfg.nfaPollBailOutMode = false;
    cfg.presenceCheckAlgorithm = PresenceCheckAlgorithm::ISO_DEP_NAK;
    cfg.nfaProprietaryCfg.protocol18092Active = 0x05;
    cfg.nfaProprietaryCfg.protocolBPrime = static_cast<int8_t>(0x80);
    cfg.nfaProprietaryCfg.protocolDual = static_cast<int8_t>(0x81);
    cfg.nfaProprietaryCfg.protocol15693 = 0x06;
    cfg.nfaProprietaryCfg.protocolKovio = static_cast<int8_t>(0x8A);
    cfg.nfaProprietaryCfg.protocolMifare = static_cast<int8_t>(0x80);
    cfg.nfaProprietaryCfg.discoveryPollKovio = 0x70;
    cfg.nfaProprietaryCfg.discoveryPollBPrime = 0x74;
    cfg.nfaProprietaryCfg.discoveryListenBPrime = static_cast<int8_t>(0xF4);
    cfg.nfaProprietaryCfg.protocolChineseId = static_cast<int8_t>(0xFF);
    cfg.defaultOffHostRoute = 0x00;
    cfg.defaultOffHostRouteFelica = 0x00;
    cfg.defaultSystemCodeRoute = 0x00;
    cfg.defaultSystemCodePowerState = 0x00;
    cfg.defaultRoute = 0x00;
    cfg.offHostESEPipeId = 0x00;
    cfg.offHostSIMPipeId = 0x00;
    cfg.maxIsoDepTransceiveLength = 0xFEFF;
    cfg.defaultIsoDepRoute = 0x00;
    cfg.t4tNfceeEnable = false;

    *_aidl_return = std::move(cfg);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::powerCycle() {
    std::shared_ptr<INfcClientCallback> cb;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);
        {
            std::lock_guard<std::mutex> cblock(mCallbackMutex);
            cb = mCallback;
        }
        if (cb == nullptr || mDevFd < 0) {
            return ndk::ScopedAStatus::fromServiceSpecificError(
                    static_cast<int32_t>(NfcStatus::FAILED));
        }
        setPower(kPwrOff);
        usleep(20000);
        setPower(kPwrOn);
        usleep(30000);
    }
    cb->sendEvent(NfcEvent::OPEN_CPLT, NfcStatus::OK);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::preDiscover() {
    std::shared_ptr<INfcClientCallback> cb;
    {
        std::lock_guard<std::mutex> lock(mCallbackMutex);
        cb = mCallback;
    }
    if (cb == nullptr) {
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }
    cb->sendEvent(NfcEvent::PRE_DISCOVER_CPLT, NfcStatus::OK);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::write(const std::vector<uint8_t>& data, int32_t* _aidl_return) {
    if (_aidl_return == nullptr) {
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }
    if (mDevFd < 0) {
        *_aidl_return = 0;
        return ndk::ScopedAStatus::fromServiceSpecificError(
                static_cast<int32_t>(NfcStatus::FAILED));
    }

    std::lock_guard<std::mutex> wlock(mWriteMutex);
    ssize_t written = TEMP_FAILURE_RETRY(::write(mDevFd, data.data(), data.size()));
    if (written < 0) {
        LOG(ERROR) << "NCI write(" << data.size() << ") failed: " << strerror(errno);
        *_aidl_return = 0;
        return ndk::ScopedAStatus::ok();
    }
    *_aidl_return = static_cast<int32_t>(written);
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::setEnableVerboseLogging(bool enable) {
    mVerbose = enable;
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::isVerboseLoggingEnabled(bool* _aidl_return) {
    if (_aidl_return != nullptr) {
        *_aidl_return = mVerbose.load();
    }
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus Nfc::controlGranted(NfcStatus* _aidl_return) {
    if (_aidl_return != nullptr) {
        *_aidl_return = NfcStatus::OK;
    }
    return ndk::ScopedAStatus::ok();
}

}  // namespace aidl::android::hardware::nfc
