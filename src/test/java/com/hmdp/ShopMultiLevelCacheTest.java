package com.hmdp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hmdp.cache.ShopMultiLevelCache;
import com.hmdp.entity.Shop;
import com.hmdp.utils.CacheClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RTopic;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 店铺多级缓存读写链路单元测试。
 */
@SuppressWarnings("unchecked")
class ShopMultiLevelCacheTest {

    private Cache<Long, Shop> local;
    private RBloomFilter<Long> bloom;
    private RTopic topic;
    private CacheClient cacheClient;
    private StringRedisTemplate redis;
    private ShopMultiLevelCache cache;
    private final Function<Long, Shop> db = id -> null;

    @BeforeEach
    void setUp() {
        local = Caffeine.newBuilder().maximumSize(100).build();
        bloom = mock(RBloomFilter.class);
        topic = mock(RTopic.class);
        cacheClient = mock(CacheClient.class);
        redis = mock(StringRedisTemplate.class);
        cache = new ShopMultiLevelCache(local, bloom, topic, cacheClient, redis);
    }

    private static Shop shop(long id) {
        Shop s = new Shop();
        s.setId(id);
        s.setName("shop-" + id);
        return s;
    }

    @Test
    void l1HitReturnsWithoutTouchingBloomOrRedis() {
        local.put(1L, shop(1));
        assertEquals("shop-1", cache.get(1L, db).getName());
        verifyNoInteractions(bloom, cacheClient);
    }

    @Test
    void bloomRejectsNonExistentIdBeforeRedis() {
        when(bloom.contains(404L)).thenReturn(false);
        assertNull(cache.get(404L, db));
        verifyNoInteractions(cacheClient);
    }

    @Test
    void invalidIdIsRejectedImmediately() {
        assertNull(cache.get(null, db));
        assertNull(cache.get(-1L, db));
        verifyNoInteractions(bloom, cacheClient);
    }

    @Test
    void l2OrDbHitBackfillsL1() {
        when(bloom.contains(2L)).thenReturn(true);
        when(cacheClient.queryWithMutex(anyString(), eq(2L), eq(Shop.class), any(), anyLong(), any(TimeUnit.class)))
                .thenReturn(shop(2));
        assertEquals("shop-2", cache.get(2L, db).getName());
        assertNotNull(local.getIfPresent(2L));
        // 第二次读取直接命中 L1
        cache.get(2L, db);
        verify(cacheClient, times(1)).queryWithMutex(anyString(), eq(2L), eq(Shop.class), any(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void bloomFalsePositiveIsNotCachedInL1() {
        when(bloom.contains(3L)).thenReturn(true);
        when(cacheClient.queryWithMutex(anyString(), eq(3L), eq(Shop.class), any(), anyLong(), any(TimeUnit.class)))
                .thenReturn(null);
        assertNull(cache.get(3L, db));
        assertNull(local.getIfPresent(3L));
    }

    @Test
    void bloomUnavailableFailsOpen() {
        when(bloom.contains(5L)).thenThrow(new IllegalStateException("Bloom filter is not initialized!"));
        when(cacheClient.queryWithMutex(anyString(), eq(5L), eq(Shop.class), any(), anyLong(), any(TimeUnit.class)))
                .thenReturn(shop(5));
        assertEquals("shop-5", cache.get(5L, db).getName());
    }

    @Test
    void evictClearsRedisLocalAndBroadcasts() {
        local.put(6L, shop(6));
        cache.evict(6L);
        verify(redis).delete("cache:shop:6");
        assertNull(local.getIfPresent(6L));
        verify(topic).publish(6L);
    }

    @Test
    void createdShopIsAddedToBloomAndNullCacheCleared() {
        cache.onCreated(7L);
        verify(bloom).add(7L);
        verify(redis).delete("cache:shop:7");
    }
}
