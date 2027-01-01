package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;
import com.example.bank.contracts.PayrollProtocol;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Real RocketMQ 5.3.2 transaction producer/checkback listener + idempotent push consumer. */
@Component
@ConditionalOnProperty(prefix = "bank.payroll.mq", name = "enabled", havingValue = "true")
public class RocketMqPayrollTransport implements PayrollTransport, InitializingBean, DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(RocketMqPayrollTransport.class);
    private final PayrollProperties props;
    private final PayrollAcceptanceTxHandler txHandler;
    private final PayrollDistributionService distribution;
    private final ObjectMapper mapper;
    private volatile TransactionMQProducer producer;
    private volatile DefaultMQPushConsumer consumer;

    public RocketMqPayrollTransport(PayrollProperties props, PayrollAcceptanceTxHandler txHandler,
                                    PayrollDistributionService distribution, ObjectMapper mapper) {
        this.props = props;
        this.txHandler = txHandler;
        this.distribution = distribution;
        this.mapper = mapper;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        PayrollProperties.Mq mq = props.getMq();
        TransactionMQProducer p = new TransactionMQProducer(mq.getProducerGroup());
        p.setNamesrvAddr(mq.getNamesrvAddr());
        p.setSendMsgTimeout(mq.getSendTimeoutMs());
        p.setRetryTimesWhenSendFailed(1);
        p.setTransactionListener(new TransactionListener() {
            @Override
            public LocalTransactionState executeLocalTransaction(Message message, Object arg) {
                LocalTransactionState state = txHandler.executeLocalTransaction(message, arg);
                if (state == LocalTransactionState.COMMIT_MESSAGE && arg instanceof PayrollAcceptanceContext ctx) {
                    String prefix = props.getTest().getUnknownAfterCommitPrefix();
                    if (prefix != null && !prefix.isEmpty()
                            && ctx.getBatch().clientBatchNo().startsWith(prefix)) {
                        ctx.outcome(PayrollTxOutcome.UNKNOWN);
                        log.warn("PAYROLL_TEST_UNKNOWN_AFTER_COMMIT clientBatchNo={} txId={}",
                                ctx.getBatch().clientBatchNo(), ctx.getTransactionId());
                        return LocalTransactionState.UNKNOW;
                    }
                }
                return state;
            }

            @Override
            public LocalTransactionState checkLocalTransaction(MessageExt message) {
                return txHandler.checkLocalTransaction(message);
            }
        });
        p.start();
        this.producer = p;

        DefaultMQPushConsumer c = new DefaultMQPushConsumer(mq.getConsumerGroup());
        c.setNamesrvAddr(mq.getNamesrvAddr());
        c.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        c.setConsumeMessageBatchMaxSize(1);
        c.setConsumeThreadMin(Math.max(1, mq.getConsumeMinThreads()));
        c.setConsumeThreadMax(Math.max(1, mq.getConsumeMaxThreads()));
        c.subscribe(mq.getTopic(), "*");
        c.registerMessageListener((MessageListenerConcurrently) (listener, context) -> {
            for (MessageExt msg : listener) {
                try {
                    PayrollBatchEvent event = mapper.readValue(msg.getBody(), PayrollBatchEvent.class);
                    if (!event.businessKey().equals(msg.getKeys())) {
                        throw new IllegalArgumentException("message key mismatch");
                    }
                    distribution.handle(event);
                } catch (Exception e) {
                    log.warn("PAYROLL_CONSUME_RETRY msgId={} cause={} detail={}", msg.getMsgId(),
                            e.getClass().getSimpleName(), safeDetail(e));
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
        c.start();
        this.consumer = c;
        log.info("RocketMQ payroll transport started topic={} producerGroup={} consumerGroup={}",
                mq.getTopic(), mq.getProducerGroup(), mq.getConsumerGroup());
    }

    private static String safeDetail(Exception e) {
        String s = e.getMessage();
        if (s == null) return "";
        String filtered = s.replaceAll("(BEN-|6222|\\b\\d{12,}\\b)", "[redacted]");
        return filtered.length() > 160 ? filtered.substring(0, 160) : filtered;
    }

    @Override
    public PayrollTxOutcome sendInTransaction(PayrollAcceptanceContext context) {
        TransactionMQProducer p = producer;
        if (p == null) throw new PaymentException(503, "PAYROLL_MQ_DISABLED", "代发事务消息生产者未启动", true);
        try {
            PayrollProperties.Mq mq = props.getMq();
            log.info("PAYROLL_HALF_SEND clientBatchNo={} businessKey={} traceId={}",
                    context.getBatch().clientBatchNo(), context.getBusinessKey(), context.getTraceId());
            Message message = new Message(mq.getTopic(), PayrollProtocol.TAG, context.getBusinessKey(),
                    mapper.writeValueAsBytes(context.event()));
            message.setKeys(context.getBusinessKey());
            p.sendMessageInTransaction(message, context);
            return context.outcome();
        } catch (Exception e) {
            log.warn("PAYROLL_SEND_UNKNOWN traceId={} cause={}", context.getTraceId(), e.getClass().getSimpleName());
            throw new PaymentException(503, "ACCEPTANCE_RESULT_UNKNOWN",
                    "半消息发送或提交结果未确定；请保留原 clientBatchNo 并安全重试", true);
        }
    }

    @Override
    public void sendRedelivery(PayrollBatchEvent event) {
        TransactionMQProducer p = producer;
        if (p == null) throw new PaymentException(503, "PAYROLL_MQ_DISABLED", "代发消息生产者未启动", true);
        try {
            PayrollProperties.Mq mq = props.getMq();
            Message message = new Message(mq.getTopic(), PayrollProtocol.TAG, event.businessKey(),
                    mapper.writeValueAsBytes(event));
            message.setKeys(event.businessKey());
            p.send(message);
        } catch (Exception e) {
            throw new PaymentException(503, "PAYROLL_MQ_UNAVAILABLE", "补投消息发送失败，将在下一扫描窗口重试", true);
        }
    }

    @Override
    public void destroy() {
        DefaultMQPushConsumer c = consumer;
        consumer = null;
        if (c != null) {
            try {
                c.shutdown();
            } catch (RuntimeException e) {
                log.warn("payroll consumer shutdown error cause={}", e.getClass().getSimpleName());
            }
        }
        TransactionMQProducer p = producer;
        producer = null;
        if (p != null) {
            try {
                p.shutdown();
            } catch (RuntimeException e) {
                log.warn("payroll producer shutdown error cause={}", e.getClass().getSimpleName());
            }
        }
    }
}
