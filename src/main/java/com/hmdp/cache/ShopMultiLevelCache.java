package com.hmdp.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.entity.Shop;
import com.hmdp.utils.CacheClient;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RTopic;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.hmdp.utils.RedisConstants.CACHE_SHOP_TTL;

/**
 * 店铺多级缓存。读链路：
 * <pre>
 * 读请求 (shopId)
 *   ├─► 1. L1 Caffeine（进程内，0 网络 IO）            命中直接返回
 *   ├─► 2. 布隆过滤器（Redisson RBloomFilter）          判定“一定不存在” → 返回 null（防穿透）
 *   ├─► 3. L2 Redis（跨节点共享）                       命中 → 回填 L1 → 返回
 *   └─► 4. 回源 MySQL + Redisson 互斥锁（防击穿）
 *           查到 → 写 Redis + 回填 L1；查不到 → 写 Redis 空值（兜底布隆误判）
 * </pre>
 * 写链路：更新 DB 并提交事务后，删除 Redis、清理本机 L1，并通过 Pub/Sub 广播让其他节点清理 L1。
 */
@Slf4j
@Component
public class ShopMultiLevelCache {

    private final Cache<Long, Shop> localCache;
    private final RBloomFilter<Long> bloomFilter;
    private final RTopic invalidateTopic;
    private final CacheClient cacheClient;
    private final StringRedisTemplate redis;
    private int listenerId = -1;

    public ShopMultiLevelCache(Cache<Long, Shop> shopLocalCache,
                               RBloomFilter<Long> shopBloomFilter,
                               RTopic shopCacheInvalidateTopic,
                               CacheClient cacheClient,
                               StringRedisTemplate redis) {
        this.localCache = shopLocalCache;
        this.bloomFilter = shopBloomFilter;
        this.invalidateTopic = shopCacheInvalidateTopic;
        this.cacheClient = cacheClient;
        this.redis = redis;
    }

    /**
     * 订阅失效广播：任一节点更新店铺后，所有节点（包括自己）都会清理对应 L1 条目。
     */
    @PostConstruct
    public void subscribe() {
        listenerId = invalidateTopic.addListener(Long.class, (channel, id) -> localCache.invalidate(id));
    }

    @PreDestroy
    public void unsubscribe() {
        if (listenerId >= 0) {
            invalidateTopic.removeListener(listenerId);
        }
    }

    /**
     * 按多级缓存链路查询店铺。
     *
     * @param id         店铺 ID
     * @param dbFallback 回源数据库的函数
     * @return 店铺；不存在时返回 null
     */
    public Shop get(Long id, Function<Long, Shop> dbFallback) {
        if (id == null || id <= 0) {
            return null;
        }
        // 1. L1 本地缓存
        Shop shop = localCache.getIfPresent(id);
        if (shop != null) {
            return shop;
        }
        // 2. 布隆过滤器：一定不存在则直接返回，不再访问 Redis / DB
        if (!mightContain(id)) {
            return null;
        }
        // 3 + 4. L2 Redis → 未命中时加分布式互斥锁回源 DB，并写 Redis（含空值缓存）
        shop = cacheClient.queryWithMutex(CACHE_SHOP_KEY, id, Shop.class, dbFallback, CACHE_SHOP_TTL, TimeUnit.MINUTES);
        // 回填 L1（空值不进入 L1，由 Redis 空值短 TTL 负责兜底）
        if (shop != null) {
            localCache.put(id, shop);
        }
        return shop;
    }

    /**
     * 新增店铺后（事务提交后）调用，把 ID 加入布隆过滤器，并清理可能存在的空值缓存。
     */
    public void onCreated(Long id) {
        if (id == null) {
            return;
        }
        bloomFilter.add(id);
        redis.delete(CACHE_SHOP_KEY + id);
    }

    /**
     * 店铺更新后（事务提交后）调用：删 L2 → 删本机 L1 → 广播其他节点删 L1。
     */
    public void evict(Long id) {
        if (id == null) {
            return;
        }
        redis.delete(CACHE_SHOP_KEY + id);
        localCache.invalidate(id);
        try {
            invalidateTopic.publish(id);
        } catch (RuntimeException e) {
            // 广播失败时依赖 L1 的短 TTL 收敛，不影响主流程
            log.warn("店铺 L1 失效广播失败, shopId={}", id, e);
        }
    }

    /**
     * 布隆过滤器判定。若过滤器未初始化（如 Redis 被清空）或访问异常，则放行（fail-open），
     * 由后续 Redis 空值缓存兜底，宁可多查一次也不能把真实存在的店铺误判为不存在。
     */
    boolean mightContain(Long id) {
        try {
            return bloomFilter.contains(id);
        } catch (RuntimeException e) {
            log.warn("店铺布隆过滤器不可用，降级放行, shopId={}", id, e);
            return true;
        }
    }
}
