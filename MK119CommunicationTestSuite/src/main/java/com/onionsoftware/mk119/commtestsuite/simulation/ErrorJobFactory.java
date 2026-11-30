package com.onionsoftware.mk119.commtestsuite.simulation;

import com.onionsoftware.mk119.commtestsuite.db.bean.error.DeviceError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.ValueError;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.io.db.DBDeviceService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 에러 스케줄용 Runnable 을 에러 종류에 맞춰 만든다.
 *  - 값 에러(SIMULATION·STATUS): {@link ValueErrorJob} — 값을 ServerData/SQL 에 쓰고 잠근다
 *  - 시스템 에러(DISCARD·TIMEOUT·GARBAGE·DISCONNECT): {@link SystemErrorJob} — 장비 서버에 System Error 를 건다
 */
@Component
@RequiredArgsConstructor
public class ErrorJobFactory {
    private final IOServerInstances ioServerInstances;
    private final DBDeviceService dbDeviceService;
    /** ErrorService ← ErrorJobFactory ← SimulationService 순환 방지용 lazy 주입. */
    @Lazy
    private final SimulationService simulationService;

    public Runnable create(DeviceError error) {
        if (error instanceof ValueError) {
            return new ValueErrorJob((ValueError) error, ioServerInstances, dbDeviceService, simulationService);
        }
        if (error instanceof SystemError) {
            return new SystemErrorJob((SystemError) error, ioServerInstances);
        }
        throw new IllegalArgumentException("Unknown error type " + error.getClass().getSimpleName());
    }
}
