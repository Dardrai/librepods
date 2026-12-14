#pragma once

#include <QFile>
#include <QLocalServer>
#include <QLocalSocket>
#include <QLockFile>
#include <sys/stat.h>
#include <unistd.h>

// Serialize the stale-socket check so simultaneous launches cannot unlink a new listener.
inline bool startOrReopen(QLocalServer &server, const QString &path)
{
    QLockFile startup(path + ".startup");
    if (!startup.tryLock(1000)) return false;
    if (server.listen(path)) return true;
    if (server.serverError() != QAbstractSocket::AddressInUseError) return false;

    QLocalSocket client;
    client.connectToServer(path);
    if (client.waitForConnected(300)) {
        if (client.write("reopen") != 6) return false;
        return client.bytesToWrite() == 0 || client.waitForBytesWritten(300);
    }

    struct stat status {};
    if (client.error() != QLocalSocket::ConnectionRefusedError ||
        lstat(QFile::encodeName(path).constData(), &status) != 0 ||
        !S_ISSOCK(status.st_mode) || status.st_uid != geteuid()) return false;
    return QLocalServer::removeServer(path) && server.listen(path);
}
