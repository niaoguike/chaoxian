package com.hmdp.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hmdp.entity.Shop;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.LongCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_INVALIDATE_TOPIC;
import static com.hmdp.utils.RedisConstants.SHOP_BLOOM_KEY;

/**
 * 店铺多级缓存相关组件装配：
 * <ul>
 *     <li>L1：Caffeine 进程内缓存</li>
 *     <li>布隆过滤器：Redisson RBloomFilter，所有节点共享同一份位图，避免新增店铺在其他节点被误判为不存在</li>
 *     <li>失效广播：Redis Pub/Sub，用于跨节点清理 L1</li>
 * </ul>
 */
@Configuration
public class ShopCacheConfig {

    /**
     * L1 本地缓存。TTL 刻意设置得远小于 Redis（30 分钟），作为跨节点失效广播丢失时的一致性兜底。
     */
    @Bean
    public Cache<Long, Shop> shopLocalCache(
            @Value("${chaoxian.cache.shop.local-max-size:10000}") long maxSize,
            @Value("${chaoxian.cache.shop.local-ttl-seconds:60}") long ttlSeconds) {
        return Caffeine.newBuilder()
                .initialCapacity(256)
                .maximumSize(maxSize)
                .expireAfterWrite(ttlSeconds, TimeUnit.SECONDS)
                .recordStats()
                .build();
    }

    /**
     * 店铺 ID 布隆过滤器。显式使用 LongCodec，保证不同节点对同一 ID 的哈希结果一致。
     * 真正的 tryInit 与数据预热由 {@link com.hmdp.cache.ShopBloomFilterInitializer} 在启动时完成。
     */
    @Bean
    public RBloomFilter<Long> shopBloomFilter(RedissonClient redissonClient) {
        return redissonClient.getBloomFilter(SHOP_BLOOM_KEY, LongCodec.INSTANCE);
    }

    /**
     * L1 失效广播频道。
     */
    @Bean
    public RTopic shopCacheInvalidateTopic(RedissonClient redissonClient) {
        return redissonClient.getTopic(CACHE_SHOP_INVALIDATE_TOPIC, LongCodec.INSTANCE);
    }
}
