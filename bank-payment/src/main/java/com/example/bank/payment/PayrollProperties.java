package com.example.bank.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** A06 payment configuration. Secrets remain environment-only; test fault controls default inert. */
@ConfigurationProperties(prefix = "bank.payroll")
public class PayrollProperties {
    private String ledgerBaseUrl = "http://127.0.0.1:18082";
    private final Mq mq = new Mq();
    private final Recovery recovery = new Recovery();
    private final Test test = new Test();

    public String getLedgerBaseUrl() { return ledgerBaseUrl; }
    public void setLedgerBaseUrl(String ledgerBaseUrl) { this.ledgerBaseUrl = ledgerBaseUrl; }
    public Mq getMq() { return mq; }
    public Recovery getRecovery() { return recovery; }
    public Test getTest() { return test; }

    public static class Mq {
        private boolean enabled = false;
        private String namesrvAddr = "127.0.0.1:9876";
        private String topic = "BANK_PAYROLL_BATCH_V1";
        private String producerGroup = "bank-payment-payroll-tx-v1";
        private String consumerGroup = "bank-payment-payroll-distributor-v1";
        private int sendTimeoutMs = 5000;
        private int consumeMinThreads = 1;
        private int consumeMaxThreads = 1;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getNamesrvAddr() { return namesrvAddr; }
        public void setNamesrvAddr(String namesrvAddr) { this.namesrvAddr = namesrvAddr; }
        public String getTopic() { return topic; }
        public void setTopic(String topic) { this.topic = topic; }
        public String getProducerGroup() { return producerGroup; }
        public void setProducerGroup(String producerGroup) { this.producerGroup = producerGroup; }
        public String getConsumerGroup() { return consumerGroup; }
        public void setConsumerGroup(String consumerGroup) { this.consumerGroup = consumerGroup; }
        public int getSendTimeoutMs() { return sendTimeoutMs; }
        public void setSendTimeoutMs(int sendTimeoutMs) { this.sendTimeoutMs = sendTimeoutMs; }
        public int getConsumeMinThreads() { return consumeMinThreads; }
        public void setConsumeMinThreads(int consumeMinThreads) { this.consumeMinThreads = consumeMinThreads; }
        public int getConsumeMaxThreads() { return consumeMaxThreads; }
        public void setConsumeMaxThreads(int consumeMaxThreads) { this.consumeMaxThreads = consumeMaxThreads; }
    }

    public static class Recovery {
        private boolean enabled = false;
        private long staleSeconds = 120;
        private long scanIntervalMs = 5000;
        private int batchLimit = 50;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getStaleSeconds() { return staleSeconds; }
        public void setStaleSeconds(long staleSeconds) { this.staleSeconds = staleSeconds; }
        public long getScanIntervalMs() { return scanIntervalMs; }
        public void setScanIntervalMs(long scanIntervalMs) { this.scanIntervalMs = scanIntervalMs; }
        public int getBatchLimit() { return batchLimit; }
        public void setBatchLimit(int batchLimit) { this.batchLimit = batchLimit; }
    }

    public static class Test {
        private int stopAfterDistributedItems = 0;
        private int delayBeforeSendMs = 0;
        private int itemDelayMs = 0;
        private String unknownAfterCommitPrefix = "";
        public int getStopAfterDistributedItems() { return stopAfterDistributedItems; }
        public void setStopAfterDistributedItems(int stopAfterDistributedItems) { this.stopAfterDistributedItems = stopAfterDistributedItems; }
        public int getDelayBeforeSendMs() { return delayBeforeSendMs; }
        public void setDelayBeforeSendMs(int delayBeforeSendMs) { this.delayBeforeSendMs = delayBeforeSendMs; }
        public int getItemDelayMs() { return itemDelayMs; }
        public void setItemDelayMs(int itemDelayMs) { this.itemDelayMs = itemDelayMs; }
        public String getUnknownAfterCommitPrefix() { return unknownAfterCommitPrefix; }
        public void setUnknownAfterCommitPrefix(String unknownAfterCommitPrefix) { this.unknownAfterCommitPrefix = unknownAfterCommitPrefix == null ? "" : unknownAfterCommitPrefix; }
    }
}
