import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;

public class E8LostCommitCheckback {
    private static String eventId;
    private static volatile boolean checked = false;
    private static volatile LocalTransactionState checkedState = null;

    public static void main(String[] args) throws Exception {
        eventId = args[0];
        // 独立 producer group：Broker 只回查消息所属 group 的在线实例。
        // 本 helper 必须**保持在线**直到回查发生，否则回查无人应答，
        // 半消息会一直停留在「未知」状态、消费组永远看不到它。
        TransactionMQProducer producer = new TransactionMQProducer("project-events-e8-checkback");
        producer.setNamesrvAddr(args[1]);
        producer.setTransactionListener(new TransactionListener() {
            @Override
            public LocalTransactionState executeLocalTransaction(Message message, Object argument) {
                return LocalTransactionState.UNKNOW;
            }

            @Override
            public LocalTransactionState checkLocalTransaction(MessageExt message) {
                try {
                    ProcessBuilder builder = new ProcessBuilder(
                            "docker", "exec", "p6-postgres", "psql", "-U", "postgres",
                            "-d", "ai_collab", "-At", "-c",
                            "select count(*) from project_event where id = '" + eventId + "'");
                    builder.redirectErrorStream(true);
                    Process process = builder.start();
                    String output = new String(process.getInputStream().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    process.waitFor();
                    LocalTransactionState state = output.endsWith("1")
                            ? LocalTransactionState.COMMIT_MESSAGE
                            : LocalTransactionState.ROLLBACK_MESSAGE;
                    checkedState = state;
                    checked = true;
                    return state;
                } catch (Exception failure) {
                    return LocalTransactionState.UNKNOW;
                }
            }
        });
        producer.start();
        Message message = new Message("project-events", eventId,
                ("{\"eventId\":\"" + eventId + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        message.putUserProperty("eventId", eventId);
        message.putUserProperty("projectId", args[2]);
        message.putUserProperty("eventType", "TASK_CREATED");
        message.putUserProperty("occurredAtMillis", String.valueOf(System.currentTimeMillis()));
        try {
            producer.sendMessageInTransaction(message, null);
        } catch (RuntimeException ignored) {
        }
        // 等待 Broker 真实回查（transactionTimeOut=6s，checkInterval=5s）
        long deadline = System.currentTimeMillis() + 180_000L;
        while (!checked && System.currentTimeMillis() < deadline) {
            Thread.sleep(500L);
        }
        if (!checked) {
            System.err.println("E8 helper: 等待 Broker 回查超时");
            producer.shutdown();
            System.exit(2);
        }
        // 回查已提交后给消费组留出处理时间，再退出
        Thread.sleep(5_000L);
        producer.shutdown();
        System.out.println("E8 helper: 回查状态=" + checkedState);
    }
}
