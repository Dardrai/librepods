#pragma once

#include <QByteArray>
#include <QMap>
#include <QString>
#include <QObject>
#include <QSet>
#include <optional>

#include "airpods_packets.h"
#include "logger.h"

class Battery : public QObject
{
    Q_OBJECT

    Q_PROPERTY(quint8 leftPodLevel READ getLeftPodLevel NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool leftPodCharging READ isLeftPodCharging NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool leftPodAvailable READ isLeftPodAvailable NOTIFY batteryStatusChanged)
    Q_PROPERTY(quint8 rightPodLevel READ getRightPodLevel NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool rightPodCharging READ isRightPodCharging NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool rightPodAvailable READ isRightPodAvailable NOTIFY batteryStatusChanged)
    Q_PROPERTY(quint8 headsetLevel READ getHeadsetLevel NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool headsetCharging READ isHeadsetCharging NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool headsetAvailable READ isHeadsetAvailable NOTIFY batteryStatusChanged)
    Q_PROPERTY(quint8 caseLevel READ getCaseLevel NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool caseCharging READ isCaseCharging NOTIFY batteryStatusChanged)
    Q_PROPERTY(bool caseAvailable READ isCaseAvailable NOTIFY batteryStatusChanged)

public:
    explicit Battery(QObject *parent = nullptr) : QObject(parent)
    {
        reset();
    }

    void reset()
    {
        primaryPod = secondaryPod = Component::Unknown;
        states[Component::Headset] = {};
        states[Component::Left] = {};
        states[Component::Right] = {};
        states[Component::Case] = {};
        emit batteryStatusChanged();
    }

    // Enum for AirPods components
    enum class Component
    {
        Unknown = 0,
        Headset = 0x01, // AirPods Max
        Right = 0x02,
        Left = 0x04,
        Case = 0x08,
    };
    Q_ENUM(Component)

    enum class BatteryStatus
    {
        Charging = 0x01,
        Discharging = 0x02,
        Disconnected = 0x04,
    };
    Q_ENUM(BatteryStatus)

    // Struct to hold battery level and status
    struct BatteryState
    {
        quint8 level = 0; // Battery level (0-100), 0 if unknown
        BatteryStatus status = BatteryStatus::Disconnected;
    };

    // Parse the battery status packet and detect primary/secondary pods
    bool parsePacket(const QByteArray &packet)
    {
        if (packet.size() < 7 || !packet.startsWith(AirPodsPackets::Parse::BATTERY_STATUS))
        {
            return false;
        }

        // Get battery count (number of components)
        quint8 batteryCount = static_cast<quint8>(packet[6]);
        if (batteryCount == 0 || batteryCount > 3 || packet.size() != 7 + 5 * batteryCount)
        {
            return false; // Invalid count or size mismatch
        }

        QMap<Component, BatteryState> newStates = states;

        // Track pods to determine primary and secondary based on order
        QSet<Component> seen;
        QList<Component> podsInPacket;
        podsInPacket.reserve(2);

        for (quint8 i = 0; i < batteryCount; ++i)
        {
            int offset = 7 + (5 * i);
            quint8 type = static_cast<quint8>(packet[offset]);

            // Verify spacer and end bytes
            if (static_cast<quint8>(packet[offset + 1]) != 0x01 ||
                static_cast<quint8>(packet[offset + 4]) != 0x01)
            {
                return false;
            }

            Component comp = static_cast<Component>(type);
            auto level = static_cast<quint8>(packet[offset + 2]);
            auto status = static_cast<BatteryStatus>(packet[offset + 3]);

            if (!states.contains(comp)) continue;
            if (seen.contains(comp) || (level > 100 && level != 0xff)) return false;
            seen.insert(comp);
            if (status == BatteryStatus::Disconnected || level == 0xff)
                newStates[comp] = {};
            else
                newStates[comp] = {level, status};

            // If this is a pod (Left or Right), add it to the list
            if (comp == Component::Left || comp == Component::Right || comp == Component::Headset)
            {
                podsInPacket.append(comp);
            }
        }

        if (seen.isEmpty()) return false;
        states = newStates;
        if (!podsInPacket.isEmpty())
        {
            const auto previous = primaryPod;
            primaryPod = podsInPacket.first();
            secondaryPod = podsInPacket.value(1, Component::Unknown);
            if (previous != primaryPod) emit primaryChanged();
        }
        emit batteryStatusChanged();
        return true;
    }

    bool parseEncryptedPacket(const QByteArray &packet, bool isLeftPodPrimary, bool podInCase, bool isHeadset)
    {
        // Validate packet size (expect 16 bytes based on provided payloads)
        if (packet.size() != 16)
        {
            return false;
        }

        // The low seven bits are a percentage. Unavailable slots must not manufacture a 0% reading.
        const auto read = [&](Component component, int index) {
            const auto raw = static_cast<quint8>(packet.at(index));
            const auto level = static_cast<quint8>(raw & 0x7f);
            if (level > 100) {
                states[component] = {};
                return false;
            }
            states[component] = {level, (raw & 0x80) ? BatteryStatus::Charging : BatteryStatus::Discharging};
            return true;
        };
        if (isHeadset) {
            if (!read(Component::Headset, isLeftPodPrimary ? 1 : 2) &&
                !read(Component::Headset, isLeftPodPrimary ? 2 : 1))
                read(Component::Headset, 3);
            primaryPod = Component::Headset;
            secondaryPod = Component::Unknown;
        } else {
            primaryPod = isLeftPodPrimary ? Component::Left : Component::Right;
            secondaryPod = isLeftPodPrimary ? Component::Right : Component::Left;
            read(primaryPod, 1);
            read(secondaryPod, 2);
            if (podInCase) read(Component::Case, 3);
        }
        emit batteryStatusChanged();
        emit primaryChanged();

        return true;
    }

    std::optional<quint8> trayLevel() const
    {
        if (primaryPod == Component::Headset) {
            if (isHeadsetAvailable()) return getHeadsetLevel();
        } else {
            if (isLeftPodAvailable() && isRightPodAvailable()) return qMin(getLeftPodLevel(), getRightPodLevel());
            if (isLeftPodAvailable()) return getLeftPodLevel();
            if (isRightPodAvailable()) return getRightPodLevel();
        }
        return std::nullopt;
    }

    Component getPrimaryPod() const { return primaryPod; }
    Component getSecondaryPod() const { return secondaryPod; }

    quint8 getLeftPodLevel() const { return states.value(Component::Left).level; }
    bool isLeftPodCharging() const { return isStatus(Component::Left, BatteryStatus::Charging); }
    bool isLeftPodAvailable() const { return !isStatus(Component::Left, BatteryStatus::Disconnected); }
    quint8 getRightPodLevel() const { return states.value(Component::Right).level; }
    bool isRightPodCharging() const { return isStatus(Component::Right, BatteryStatus::Charging); }
    bool isRightPodAvailable() const { return !isStatus(Component::Right, BatteryStatus::Disconnected); }
    quint8 getCaseLevel() const { return states.value(Component::Case).level; }
    bool isCaseCharging() const { return isStatus(Component::Case, BatteryStatus::Charging); }
    bool isCaseAvailable() const { return !isStatus(Component::Case, BatteryStatus::Disconnected); }
    quint8 getHeadsetLevel() const { return states.value(Component::Headset).level; }
    bool isHeadsetCharging() const { return isStatus(Component::Headset, BatteryStatus::Charging); }
    bool isHeadsetAvailable() const { return !isStatus(Component::Headset, BatteryStatus::Disconnected); }

signals:
    void batteryStatusChanged();
    void primaryChanged();

private:
    bool isStatus(Component component, BatteryStatus status) const
    {
        return states.value(component).status == status;
    }

    QMap<Component, BatteryState> states;
    Component primaryPod;
    Component secondaryPod;
};
