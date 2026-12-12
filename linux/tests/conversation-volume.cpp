#include "media/mediacontroller.h"
#include "logger.h"
#include <QCoreApplication>
#include <QProcess>
#include <QThread>

Q_LOGGING_CATEGORY(librepods, "librepods")

static QByteArray pactl(const QStringList &args)
{
    QProcess command;
    command.start("pactl", args);
    if (!command.waitForFinished(2000) || command.exitCode() != 0)
        qFatal("pactl failed: %s", command.readAllStandardError().constData());
    return command.readAllStandardOutput();
}

int main(int argc, char **argv)
{
    QCoreApplication app(argc, argv);
    const QString mac = "AA_BB_CC_DD_EE_FF";
    const QString buds = "bluez_output." + mac + ".1";
    const auto volume = [](const QString &sink) { return pactl({"get-sink-volume", sink}); };
    if (qgetenv("PULSE_SERVER") != "unix:" + qgetenv("PULSE_RUNTIME_PATH") + "/native" ||
        !pactl({"list", "short", "modules"}).contains("sink_name=other channels=2"))
        qFatal("Run using with-test-audio.sh");

    const auto addBuds = [&] {
        return QString::fromUtf8(pactl({"load-module", "module-null-sink", "sink_name=" + buds, "channels=2"}).trimmed());
    };
    const auto originalId = addBuds();
    pactl({"set-default-sink", buds});
    pactl({"set-sink-volume", buds, "41239", "32820"});
    const auto initial = volume(buds);
    const auto other = volume("other");
    MediaController media;
    media.setConnectedDeviceMacAddress(mac);
    const auto event = [&](char flag) {
        media.handleConversationalAwareness(QByteArray(9, 0) + flag);
    };
    event(1);
    const auto lowered = volume(buds);
    if (!lowered.contains("8247 /") || !lowered.contains("6564 /")) qFatal("Wrong channel volumes");
    event(1);
    if (volume(buds) != lowered) qFatal("Repeated speech stacked");
    event(8);
    if (volume(buds) != initial) qFatal("Disable did not restore balance");

    event(1);
    pactl({"set-default-sink", "other"});
    for (int i = 0; i < 50 && volume(buds) != initial; ++i) {
        QCoreApplication::processEvents();
        QThread::msleep(10);
    }
    if (volume(buds) != initial) qFatal("Route change left the AirPods quiet");
    event(1);
    event(2);
    if (volume("other") != other) qFatal("Changed another output");
    pactl({"set-default-sink", buds});
    event(1);
    pactl({"set-sink-volume", buds, "33001"});
    const auto manual = volume(buds);
    event(1);
    event(2);
    if (volume(buds) != manual) qFatal("Overrode manual change");
    event(1);
    media.setConnectedDeviceMacAddress({});
    event(1);
    if (volume(buds) != manual) qFatal("Stale device after disconnect");

    media.setConnectedDeviceMacAddress(mac);
    event(1);
    pactl({"unload-module", originalId});
    const auto replacementId = addBuds();
    // Same name and level, different output. It does not own the original restore.
    pactl({"set-sink-volume", buds, "6600"});
    const auto replacement = volume(buds);
    event(2);
    if (volume(buds) != replacement) qFatal("Restored onto a replacement sink");
    pactl({"set-default-sink", buds});
    event(1);
    pactl({"unload-module", replacementId});
    event(8); // A negative lookup result must wake the PulseAudio waiter.
    if (volume("other") != other) qFatal("Missing AirPods affected another output");
}
