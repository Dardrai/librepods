#include "deviceinfo.hpp"
#include <QMetaProperty>
#include <QTemporaryDir>

Q_LOGGING_CATEGORY(librepods, "librepods")

int main()
{
    DeviceInfo info;
    QTemporaryDir tmp;
    if (!tmp.isValid()) qFatal("Missing test settings directory");
    QSettings settings(tmp.filePath("devices.ini"), QSettings::IniFormat);
    if (!info.reconnectTarget().isEmpty()) qFatal("New installation has no reconnect target");
    const auto address = QStringLiteral("AA:BB:CC:DD:EE:FF");
    info.setBluetoothAddress(address);
    if (!info.reconnectTarget().isEmpty()) qFatal("Unconfirmed connection armed a handoff");
    info.confirmPair(settings);
    info.setBluetoothAddress("00:11:22:33:44:55");
    const auto prop = info.metaObject()->property(info.metaObject()->indexOfProperty("hearingAidEnabled"));
    if (!prop.isValid() || prop.isWritable() || info.hearingAidReported()) qFatal("Hearing Aid must be read-only and initially unknown");
    if (AirPodsPackets::HearingAid::parseState(AirPodsPackets::HearingAid::HEADER + char(1)).has_value() ||
        AirPodsPackets::HearingAid::parseState(ControlCommand::createCommand(0x2d, 1, 1)).has_value())
        qFatal("Truncated or unrelated packets cannot confirm a hearing setting");
    info.setHearingAidReport(AirPodsPackets::HearingAid::parseState(ControlCommand::createCommand(0x2c, 1, 2)));
    if (!info.hearingAidReported() || info.hearingAidEnabled()) qFatal("Lost enrolled Off");
    info.setHearingAidReport(AirPodsPackets::HearingAid::parseState(ControlCommand::createCommand(0x2c, 2, 1)));
    if (info.hearingAidReported()) qFatal("Contradictory status must remain unknown");
    info.setHearingAidReport(AirPodsPackets::HearingAid::parseState(ControlCommand::createCommand(0x2c, 1, 1)));
    if (!info.hearingAidEnabled()) qFatal("Missing Hearing Aid status");
    namespace OneBud = AirPodsPackets::OneBudANCMode;
    if (OneBud::ENABLED != ControlCommand::createCommand(0x1b, 1) ||
        OneBud::DISABLED != ControlCommand::createCommand(0x1b, 2) ||
        OneBud::parseState(OneBud::ENABLED) != true || OneBud::parseState(OneBud::DISABLED) != false ||
        OneBud::parseState(OneBud::HEADER) || OneBud::parseState(AirPodsPackets::ConversationalAwareness::ENABLED))
        qFatal("One Bud ANC must match its own complete control report");
    if (info.metaObject()->property(info.metaObject()->indexOfProperty("oneBudANCMode")).isWritable())
        qFatal("The switch must use the command sender");
    info.setOneBudANCMode(true);
    info.setConversationalAwareness(true);
    info.setAdaptiveNoiseLevel(70);
    info.reset();
    if (info.oneBudANCMode() || info.conversationalAwareness() || info.adaptiveNoiseLevel() != 50)
        qFatal("Listening settings leaked across connections");
    if (info.hearingAidReported() || !info.bluetoothAddress().isEmpty() || info.reconnectTarget() != address)
        qFatal("Disconnect must clear live data and preserve only the confirmed target");
    DeviceInfo reopened;
    reopened.loadFromSettings(settings);
    if (reopened.reconnectTarget() != address || !reopened.bluetoothAddress().isEmpty() || reopened.hearingAidReported())
        qFatal("Saved target must not become an active route or a hearing setting");
    namespace Pairing = AirPodsPackets::MagicPairing;
    auto packet = Pairing::MAGIC_CLOUD_KEYS_HEADER + QByteArray::fromHex("01001000") + QByteArray(16, 0)
        + QByteArray::fromHex("04001000") + QByteArray(16, 0);
    if (!Pairing::parseMagicCloudKeysPacket(packet) || Pairing::parseMagicCloudKeysPacket(packet.chopped(1)))
        qFatal("Partial pairing responses must not replace saved settings");
    packet[27] = 0;
    if (Pairing::parseMagicCloudKeysPacket(packet)) qFatal("Invalid second record accepted as a pair");
    Battery *battery = info.getBattery();
    info.getEarDetection()->overrideEarDetectionStatus(true, false);
    int changed = 0;
    QObject::connect(&info, &DeviceInfo::primaryChanged, [&] { ++changed; });

    const auto left = QByteArray::fromHex("04014b0201");
    const auto right = QByteArray::fromHex("0201440201");
    const auto pair = AirPodsPackets::Parse::BATTERY_STATUS + char(2);
    if (!battery->parsePacket(pair + left + right) || !info.isLeftPodInEar() || info.isRightPodInEar())
        qFatal("Left primary should be in ear");
    if (!battery->parsePacket(pair + right + left) || info.isLeftPodInEar() || !info.isRightPodInEar() || changed != 2)
        qFatal("Primary changes must update the in-ear indicators");
    if (info.batteryStatus() != "Left: 75%, Right: 68%") qFatal("Missing case advertised as empty");
    if (battery->parsePacket(pair + left + left) || battery->parsePacket(pair + left) ||
        battery->parsePacket(pair + left + QByteArray::fromHex("0201650201")) || changed != 2)
        qFatal("Invalid battery records should be ignored atomically");
    if (!battery->parsePacket(pair + left + QByteArray::fromHex("0201ff0401")) || battery->isRightPodAvailable())
        qFatal("Unavailable pod still shown");

    const int beforeReset = changed;
    info.reset();
    if (changed != beforeReset + 1 || info.isLeftPodInEar() || info.isRightPodInEar())
        qFatal("Reset should clear both ear indicators and notify their bindings");
    info.getEarDetection()->overrideEarDetectionStatus(false, true);
    if (info.isLeftPodInEar() || info.isRightPodInEar()) qFatal("Previous role survived reset");
    QByteArray advert(16, char(0xff));
    advert[1] = 0;
    battery->parseEncryptedPacket(advert, true, true, false);
    if (!battery->isLeftPodAvailable() || battery->getLeftPodLevel() != 0 ||
        battery->isRightPodAvailable() || battery->isCaseAvailable())
        qFatal("A real zero is different from an unavailable advertising slot");
    advert[2] = 55;
    advert[3] = 25;
    battery->parseEncryptedPacket(advert, true, true, false);
    if (!battery->isRightPodAvailable() || !battery->isCaseAvailable()) qFatal("Missing available components");
    if (battery->trayLevel() != 0) qFatal("The tray should show an empty bud even with another charged bud");
    advert[1] = char(0xff);
    advert[3] = char(0xff);
    battery->parseEncryptedPacket(advert, true, false, false);
    if (info.batteryStatus() != "Right: 55%, Case: 25%") qFatal("Stale tray description after BLE update");
    if (battery->trayLevel() != 55) qFatal("The case must not count as a second bud");
    if (battery->isLeftPodAvailable() || !battery->isCaseAvailable() || battery->getCaseLevel() != 25)
        qFatal("Explicitly unavailable pod and omitted case should be handled separately");
    battery->parseEncryptedPacket(advert, true, true, false);
    if (battery->isCaseAvailable()) qFatal("Old case level survived an unavailable case reading");
    info.reset();
    advert[1] = 45;
    advert[2] = char(0x80 | 70);
    battery->parseEncryptedPacket(advert, false, false, true);
    if (!battery->isHeadsetAvailable() || !battery->isHeadsetCharging() || battery->getHeadsetLevel() != 70)
        qFatal("Headset should prefer the first mapped level and its charging bit");
    advert[1] = advert[2] = char(0xff);
    advert[3] = 33;
    battery->parseEncryptedPacket(advert, false, false, true);
    if (battery->trayLevel() != 33 || battery->isHeadsetCharging())
        qFatal("Headset should use the third slot when both preferred slots are unavailable");
    advert[3] = char(0x7f);
    battery->parseEncryptedPacket(advert, false, false, true);
    if (battery->isHeadsetAvailable() || battery->trayLevel()) qFatal("Stale headset level survived three missing slots");
    return 0;
}
