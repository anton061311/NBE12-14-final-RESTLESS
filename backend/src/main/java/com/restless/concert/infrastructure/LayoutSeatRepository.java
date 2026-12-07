package com.restless.concert.infrastructure;

import com.restless.concert.domain.LayoutSeat;
import com.restless.concert.domain.LayoutSeatId;
import java.util.List;
import java.util.Collection;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface LayoutSeatRepository extends JpaRepository<LayoutSeat, LayoutSeatId> {

    List<LayoutSeat> findAllById_LayoutId(Long layoutId);

    List<LayoutSeat> findAllById_LayoutIdIn(Collection<Long> layoutIds);

    @Query("select s.id.layoutId, count(s) from LayoutSeat s where s.sellable = true group by s.id.layoutId")
    List<Object[]> countSellableByLayout();
}
