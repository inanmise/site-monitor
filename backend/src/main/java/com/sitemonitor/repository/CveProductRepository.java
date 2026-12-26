package com.sitemonitor.repository;

import com.sitemonitor.model.CveProduct;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CveProductRepository extends JpaRepository<CveProduct, Long> {
}
