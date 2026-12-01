package com.catchtable.store.controller;


import com.catchtable.metric.BusinessMetricRecorder;
import com.catchtable.store.dto.CategoryResponse;
import com.catchtable.store.dto.MapBoundsCondition;
import com.catchtable.store.dto.MapBoundsListCondition;
import com.catchtable.store.dto.MapMarkerListResponse;
import com.catchtable.store.dto.MapStoreListResponse;
import com.catchtable.store.dto.NearbyStoreCondition;
import com.catchtable.store.dto.NearbyStoreListResponse;
import com.catchtable.store.dto.NearbyStoreSort;
import com.catchtable.store.dto.StoreDetailResponse;
import com.catchtable.store.dto.StoreListResponse;
import com.catchtable.store.dto.StoreSearchCondition;
import com.catchtable.store.service.MapBoundsService;
import com.catchtable.store.service.NearbyStoreService;
import com.catchtable.store.service.StoreService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/user")
public class UserStoreController {

    private final StoreService service;
    private final BusinessMetricRecorder metricRecorder;
    private final NearbyStoreService nearbyStoreService;
    private final MapBoundsService mapBoundsService;

    @GetMapping("/categories")
    public ResponseEntity<List<CategoryResponse>> getCategories()
    {
        return ResponseEntity.ok(service.getCategories());
    }

    @GetMapping("/stores")
    public ResponseEntity<StoreListResponse> searchStores(@Valid @ModelAttribute StoreSearchCondition condition)
    {
        StoreListResponse response = service.searchStores(condition);
        // 키워드 검색 한 번은 첫 페이지 요청 한 번으로 센다
        if (condition.keyword() != null && condition.page() == 0) {
            boolean filtered = condition.category() != null || condition.partySize() != null
                    || condition.hasDateTime();
            metricRecorder.recordSearch(condition.keyword(), filtered, response.stores().size());
        }
        return ResponseEntity.ok(response);
    }

    @GetMapping("/stores/home")
    public ResponseEntity<NearbyStoreListResponse> getNearbyStores(@Valid @ModelAttribute NearbyStoreCondition condition,
                                                                   @RequestParam(required = false) NearbyStoreSort sort)
    {
        return ResponseEntity.ok(nearbyStoreService.getNearbyStores(condition, sort));
    }

    @GetMapping("/stores/map/radius")
    public ResponseEntity<MapStoreListResponse> getMapStoresByRadius(@Valid @ModelAttribute NearbyStoreCondition condition)
    {
        return ResponseEntity.ok(nearbyStoreService.getMapStores(condition));
    }

    @GetMapping("/stores/map/bounds")
    public ResponseEntity<MapStoreListResponse> getMapStoresByBounds(@Valid @ModelAttribute MapBoundsListCondition condition)
    {
        return ResponseEntity.ok(mapBoundsService.getStores(condition));
    }

    @GetMapping("/stores/map/bounds/markers")
    public ResponseEntity<MapMarkerListResponse> getMapMarkers(@Valid @ModelAttribute MapBoundsCondition condition)
    {
        return ResponseEntity.ok(mapBoundsService.getMarkers(condition));
    }

    @GetMapping("/stores/{storeId}")
    public ResponseEntity<StoreDetailResponse> getStoreDetail(@PathVariable Long storeId)
    {
        return ResponseEntity.ok(service.getStoreDetail(storeId));
    }
}
