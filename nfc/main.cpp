#define LOG_TAG "android.hardware.nfc-service.pn548"

#include "Nfc.h"

#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>

using aidl::android::hardware::nfc::Nfc;

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(4);
    ABinderProcess_startThreadPool();
    std::shared_ptr<Nfc> nfc = ndk::SharedRefBase::make<Nfc>();

    const std::string instance = std::string() + Nfc::descriptor + "/default";
    binder_status_t status =
            AServiceManager_addService(nfc->asBinder().get(), instance.c_str());
    if (status != STATUS_OK) {
        LOG(ERROR) << "Failed to register " << instance << ": " << status;
        return 1;
    }

    LOG(INFO) << "PN548 AIDL NFC HAL Ready.";
    ABinderProcess_joinThreadPool();
    return 1;
}
