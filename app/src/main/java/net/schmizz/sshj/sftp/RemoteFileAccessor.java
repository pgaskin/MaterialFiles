/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package net.schmizz.sshj.sftp;

import net.schmizz.concurrent.Promise;

import java.io.IOException;

import androidx.annotation.NonNull;

public class RemoteFileAccessor {
    private RemoteFileAccessor() {}

    @NonNull
    public static Promise<Response, SFTPException> asyncRead(@NonNull RemoteFile file, long offset,
                                                             int length) throws IOException {
        return file.asyncRead(offset, length);
    }

    // A request that starts with the handle of the file.
    @NonNull
    public static Request newRequest(@NonNull RemoteFile file, @NonNull PacketType type) {
        return file.newRequest(type);
    }

    @NonNull
    public static byte[] getHandle(@NonNull RemoteFile file) {
        return file.handle;
    }

    @NonNull
    public static SFTPEngine getRequester(@NonNull RemoteFile file) {
        return file.requester;
    }

    // Unlike SFTPEngine.supportsServerExtension(), this also works for extensions without a domain
    // like copy-data.
    public static boolean hasServerExtension(@NonNull SFTPEngine engine, @NonNull String name) {
        return engine.serverExtensions.containsKey(name);
    }
}
