package com.onionsoftware.mk119.commtestsuite.db.repository;

import com.onionsoftware.mk119.commtestsuite.db.bean.error.DeviceError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SimulationError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.StatusError;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/** 모든 모드를 한 저장소로 다룬다. 조회는 다형(모드 테이블을 outer join)이다 */
public interface ErrorRepository extends JpaRepository<DeviceError, Integer> {
    List<DeviceError> findByDeviceIdOrderByIdAsc(Integer deviceId);

    List<DeviceError> findByDeviceIdAndEnabledOrderByIdAsc(Integer deviceId, int enabled);

    @Query("select e from SimulationError e where e.simulation.id = :simulationId")
    List<SimulationError> findSimulationErrorsBySimulationId(@Param("simulationId") Integer simulationId);

    @Query("select e from StatusError e where e.simulation.id = :simulationId")
    List<StatusError> findStatusErrorsBySimulationId(@Param("simulationId") Integer simulationId);
}
