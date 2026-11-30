package com.onionsoftware.mk119.commtestsuite.simulation;

import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import lombok.RequiredArgsConstructor;

/**
 * System Error(DISCARD·TIMEOUT·GARBAGE·DISCONNECT) 하나의 확률 판정. 발동하면 장비 서버에 durationSeconds 동안 건다.
 * ErrorJobFactory 가 만들고 ErrorService 가 interval 마다 돌린다.
 */
@RequiredArgsConstructor
public class SystemErrorJob implements Runnable {
    private final SystemError error;
    private final IOServerInstances ioServerInstances;

    @Override
    public void run() {
        int deviceId = error.getDevice().getId();
        ioServerInstances.getServerInstance(deviceId).ifPresent(server -> {
            // 이미 시스템 에러가 활성 중이면 건너뛴다
            if (server.isSystemErrorActive()) {
                return;
            }
            if (error.shouldFire()) {
                server.activateSystemError(error);
            }
        });
    }
}
