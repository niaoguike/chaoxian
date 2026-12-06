package com.hmdp.cache;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时初始化并预热店铺布隆过滤器。
 * <p>
 * 每次启动都会全量（按主键分批）把店铺 ID 写入过滤器：add 操作幂等，
 * 这样即使上一次预热中途失败、或 Redis 数据丢失后重建，也不会出现“真实存在却被判定不存在”的漏判。
 */
@Slf4j
@Component
public class ShopBloomFilterInitializer implements ApplicationRunner {

    private static final int BATCH_SIZE = 1000;

    private final RBloomFilter<Long> bloomFilter;
    private final ShopMapper shopMapper;
    private final long expectedInsertions;
    private final double falseProbability;

    public ShopBloomFilterInitializer(RBloomFilter<Long> shopBloomFilter,
                                      ShopMapper shopMapper,
                                      @Value("${chaoxian.cache.shop.bloom-expected-insertions:1000000}") long expectedInsertions,
                                      @Value("${chaoxian.cache.shop.bloom-false-probability:0.01}") double falseProbability) {
        this.bloomFilter = shopBloomFilter;
        this.shopMapper = shopMapper;
        this.expectedInsertions = expectedInsertions;
        this.falseProbability = falseProbability;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            boolean created = bloomFilter.tryInit(expectedInsertions, falseProbability);
            long loaded = preload();
            log.info("店铺布隆过滤器预热完成, newlyCreated={}, loaded={}", created, loaded);
        } catch (RuntimeException e) {
            // 预热失败不阻断启动：ShopMultiLevelCache 在过滤器不可用时会 fail-open
            log.error("店铺布隆过滤器预热失败，读链路将降级为跳过布隆判定", e);
        }
    }

    /**
     * 按主键游标分批加载店铺 ID，避免一次性拉取全表。
     *
     * @return 写入的 ID 数量
     */
    long preload() {
        long lastId = 0L, total = 0L;
        while (true) {
            List<Object> ids = shopMapper.selectObjs(new QueryWrapper<Shop>()
                    .select("id").gt("id", lastId).orderByAsc("id").last("LIMIT " + BATCH_SIZE));
            if (ids == null || ids.isEmpty()) {
                return total;
            }
            for (Object raw : ids) {
                long id = ((Number) raw).longValue();
                bloomFilter.add(id);
                lastId = id;
                total++;
            }
            if (ids.size() < BATCH_SIZE) {
                return total;
            }
        }
    }
}
