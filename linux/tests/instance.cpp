#include "instance.hpp"
#include <QCoreApplication>
#include <QTemporaryDir>

int main(int argc, char **argv)
{
    QCoreApplication app(argc, argv);
    QTemporaryDir directory;
    if (!directory.isValid()) qFatal("Temporary directory failed");
    const auto path = directory.filePath("app_server");
    QLocalServer owner;
    if (!startOrReopen(owner, path) || !owner.isListening()) qFatal("First launch failed");
    for (int attempt = 0; attempt < 2; ++attempt) {
        QLocalServer second;
        if (!startOrReopen(second, path) || second.isListening() || !owner.waitForNewConnection(500))
            qFatal("Second launch replaced the active listener");
        auto *client = owner.nextPendingConnection();
        if (!client->bytesAvailable()) client->waitForReadyRead(500);
        if (client->readAll() != "reopen") qFatal("Lost reopen command");
    }
    // Leave the socket node behind as if the first process had crashed.
    if (!QFile::rename(path, path + ".stale")) qFatal("Could not save stale socket");
    owner.close();
    if (!QFile::rename(path + ".stale", path) || !startOrReopen(owner, path) || !owner.isListening())
        qFatal("Stale socket blocked the next launch");
    owner.close();
    QFile obstacle(path);
    if (!obstacle.open(QIODevice::WriteOnly)) qFatal("Test setup failed");
    obstacle.close();
    if (startOrReopen(owner, path) || !obstacle.exists()) qFatal("Unrelated file at socket path removed");
    return 0;
}
