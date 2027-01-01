package com.example.bank.payment;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Test fixture cleanup only: migrator credentials come from the repo-external isolated test env file. */
final class A06TestDb {
    private A06TestDb() {
    }

    static JdbcTemplate cleaner() {
        String url = System.getenv("BANK_PAYMENT_TEST_DB_URL");
        String password = System.getenv("BANK_PAYMENT_TEST_MIGRATOR_PASSWORD");
        if (url == null || password == null) {
            throw new IllegalStateException("A06 isolated MySQL test environment is not loaded");
        }
        DriverManagerDataSource ds = new DriverManagerDataSource(url, "bank_payment_migrator", password);
        ds.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return new JdbcTemplate(ds);
    }

    static void clean(JdbcTemplate jdbc) {
        jdbc.update("DELETE FROM payroll_inbox");
        jdbc.update("DELETE FROM payroll_tx_check_log");
        jdbc.update("DELETE FROM payroll_payment_task");
        jdbc.update("DELETE FROM payroll_item");
        jdbc.update("DELETE FROM payroll_tx_decision");
        jdbc.update("DELETE FROM payroll_batch");
    }
}
