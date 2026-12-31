package com.sitemonitor.repository;

import com.sitemonitor.model.CveSyncState;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CveSyncStateRepository extends JpaRepository<CveSyncState, Long> {
}
