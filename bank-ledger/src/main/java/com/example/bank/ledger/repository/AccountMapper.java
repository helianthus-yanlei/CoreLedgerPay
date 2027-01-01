package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.AccountEntity;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** account 表 Mapper（SQL 见 resources/mapper/AccountMapper.xml）。 */
public interface AccountMapper {

    int insert(AccountEntity entity);

    AccountEntity findById(@Param("accountId") String accountId);

    /**
     * 按账户 ID 升序锁定读（SELECT ... ORDER BY account_id FOR UPDATE），所有写路径使用同一锁序。
     */
    List<AccountEntity> lockByIds(@Param("accountIds") List<String> accountIds);

    /**
     * 条件更新余额并递增版本；返回受影响行数，调用方断言为 1。
     */
    int updateBalance(@Param("accountId") String accountId,
                      @Param("bookFen") long bookFen,
                      @Param("expectedVersion") long expectedVersion,
                      @Param("updatedAt") LocalDateTime updatedAt);

    /** 条件更新冻结余额并递增版本（A02 人工冻结/解冻）。 */
    int updateFrozen(@Param("accountId") String accountId,
                     @Param("frozenFen") long frozenFen,
                     @Param("expectedVersion") long expectedVersion,
                     @Param("updatedAt") LocalDateTime updatedAt);

    /** 条件更新账户状态并递增版本（A02 限制/解除/待销户/已销户）。 */
    int updateStatus(@Param("accountId") String accountId,
                     @Param("status") String status,
                     @Param("expectedVersion") long expectedVersion,
                     @Param("updatedAt") LocalDateTime updatedAt);
}
