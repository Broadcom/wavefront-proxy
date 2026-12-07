package com.wavefront.agent.queueing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableList;
import com.wavefront.agent.data.DefaultEntityPropertiesForTesting;
import com.wavefront.agent.data.LineDelimitedDataSubmissionTask;
import com.wavefront.data.ReportableEntityType;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

/**
 * Verifies that {@link FileBasedTaskQueue#add} is safe under concurrent writers, which is how it
 * is used in production: the sender flush loop, the WF-3 buffer drain, the memory-guard drain and
 * the retry {@link QueueProcessor} can all add to the same queue at the same time.
 */
@RunWith(Parameterized.class)
public class FileBasedTaskQueueTest {
  private static final String HANDLE = "2878";

  @Rule public final Timeout timeout = Timeout.seconds(120);

  private final TaskConverter.CompressionType compression;
  private final boolean sharded;
  private final List<File> tempFiles = new ArrayList<>();
  private final ExecutorService executor = Executors.newCachedThreadPool();

  public FileBasedTaskQueueTest(TaskConverter.CompressionType compression, boolean sharded) {
    this.compression = compression;
    this.sharded = sharded;
  }

  @Parameters(name = "{0}-sharded={1}")
  public static Collection<Object[]> params() {
    List<Object[]> params = new ArrayList<>();
    for (TaskConverter.CompressionType c : TaskConverter.CompressionType.values()) {
      params.add(new Object[] {c, false});
      params.add(new Object[] {c, true});
    }
    return params;
  }

  @After
  public void cleanup() {
    executor.shutdownNow();
    for (File f : tempFiles) {
      File[] siblings = f.getParentFile().listFiles((d, n) -> n.startsWith(f.getName()));
      if (siblings != null) for (File s : siblings) s.delete();
      f.delete();
    }
  }

  private FileBasedTaskQueue<LineDelimitedDataSubmissionTask> newQueue(int shardBytes)
      throws Exception {
    File file = File.createTempFile("fileBasedTaskQueueTest", ".spool");
    tempFiles.add(file);
    file.delete();
    com.wavefront.agent.queueing.QueueFile qf;
    if (sharded) {
      qf =
          new ConcurrentShardedQueueFile(
              file.getCanonicalPath(),
              ".spool",
              shardBytes,
              s ->
                  new TapeQueueFile(
                      new com.squareup.tape2.QueueFile.Builder(new File(s)).build()));
    } else {
      qf =
          new ConcurrentQueueFile(
              new TapeQueueFile(new com.squareup.tape2.QueueFile.Builder(file).build()));
    }
    return new FileBasedTaskQueue<LineDelimitedDataSubmissionTask>(
        qf, new RetryTaskConverter<LineDelimitedDataSubmissionTask>(HANDLE, compression));
  }

  private LineDelimitedDataSubmissionTask task(
      TaskQueue<LineDelimitedDataSubmissionTask> queue, List<String> payload) {
    return new LineDelimitedDataSubmissionTask(
        null,
        UUID.randomUUID(),
        new DefaultEntityPropertiesForTesting(),
        queue,
        "wavefront",
        ReportableEntityType.POINT,
        HANDLE,
        payload,
        () -> 12345L);
  }

  /** Deterministic, self-describing payload so any byte-level mixing is detected on read-back. */
  private static List<String> payload(int writer, int seq, int lines, Random rnd) {
    List<String> out = new ArrayList<>(lines);
    for (int i = 0; i < lines; i++) {
      // includes quotes, backslashes and unicode: the characters whose corruption surfaced as
      // "illegal unquoted character" / "invalid escape" in production
      out.add(
          "\"metric.w" + writer + ".s" + seq + "\" " + rnd.nextInt(1000) + " source=\"h\\" + i
              + "\" tag=\"é中\"");
    }
    return out;
  }

  private static String key(LineDelimitedDataSubmissionTask t) {
    String first = t.payload().get(0);
    return first.substring(0, first.indexOf("\" "));
  }

  private void runWriters(
      TaskQueue<LineDelimitedDataSubmissionTask> queue,
      int writers,
      int perWriter,
      int minLines,
      int maxLines)
      throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int w = 0; w < writers; w++) {
      final int writer = w;
      futures.add(
          executor.submit(
              () -> {
                Random rnd = new Random(writer);
                start.await();
                for (int s = 0; s < perWriter; s++) {
                  int lines = minLines + rnd.nextInt(maxLines - minLines + 1);
                  task(queue, payload(writer, s, lines, rnd)).enqueue(null);
                }
                return null;
              }));
    }
    start.countDown();
    for (Future<?> f : futures) f.get(120, TimeUnit.SECONDS);
  }

  /** Reads every task back and verifies each decodes and carries an intact payload. */
  private Set<String> drainAndVerify(TaskQueue<LineDelimitedDataSubmissionTask> queue) {
    Set<String> seen = new HashSet<>();
    int undecodable = 0;
    for (LineDelimitedDataSubmissionTask t : queue) {
      if (t == null) {
        undecodable++;
        continue;
      }
      assertTrue(seen.add(key(t)));
      String k = key(t);
      for (String line : t.payload()) {
        assertTrue("payload mixed between writers: " + line, line.startsWith(k + "\" "));
      }
    }
    assertEquals("tasks that failed to deserialize", 0, undecodable);
    return seen;
  }

  @Test
  public void addAndReadBackSingleThread() throws Exception {
    FileBasedTaskQueue<LineDelimitedDataSubmissionTask> queue = newQueue(1024 * 1024);
    LineDelimitedDataSubmissionTask t = task(queue, ImmutableList.of("a 1", "b 2", "c 3"));
    t.enqueue(null);
    assertEquals(1, queue.size());
    assertEquals(Long.valueOf(3), queue.weight());
    LineDelimitedDataSubmissionTask head = queue.peek();
    assertNotNull(head);
    assertEquals(ImmutableList.of("a 1", "b 2", "c 3"), head.payload());
    queue.remove();
    assertEquals(0, queue.size());
    assertEquals(Long.valueOf(0), queue.weight());
  }

  /** Four concurrent writers, mirroring flush loop + WF-3 drain + memory guard + retry. */
  @Test
  public void concurrentAddsProduceNoCorruptTasks() throws Exception {
    FileBasedTaskQueue<LineDelimitedDataSubmissionTask> queue = newQueue(256 * 1024);
    int writers = 4;
    int perWriter = 150;
    runWriters(queue, writers, perWriter, 1, 400);
    assertEquals(writers * perWriter, queue.size());
    assertEquals(writers * perWriter, drainAndVerify(queue).size());
  }

  /** Many more writers than cores, plus tasks big enough to span shard rollover. */
  @Test
  public void heavyContentionWithLargeTasks() throws Exception {
    FileBasedTaskQueue<LineDelimitedDataSubmissionTask> queue = newQueue(512 * 1024);
    int writers = 12;
    int perWriter = 10;
    runWriters(queue, writers, perWriter, 500, 1500);
    assertEquals(writers * perWriter, queue.size());
    assertEquals(writers * perWriter, drainAndVerify(queue).size());
  }

  /**
   * Prod-like: a backlog written by concurrent writers is then consumed the way {@link
   * QueueProcessor} does it (peek, use, remove). Every task must come back intact exactly once and
   * the weight accounting must return to zero.
   */
  @Test
  public void backlogWrittenConcurrentlyDrainsLikeQueueProcessor() throws Exception {
    FileBasedTaskQueue<LineDelimitedDataSubmissionTask> queue = newQueue(256 * 1024);
    int writers = 4;
    int perWriter = 30;
    runWriters(queue, writers, perWriter, 1, 200);

    Set<String> consumed = new HashSet<>();
    while (queue.size() > 0) {
      LineDelimitedDataSubmissionTask t = queue.peek();
      assertNotNull("corrupt task at head of queue", t);
      String k = key(t);
      for (String line : t.payload()) {
        assertTrue("payload mixed between writers: " + line, line.startsWith(k + "\" "));
      }
      assertTrue("duplicate task " + k, consumed.add(k));
      queue.remove();
    }
    assertEquals(writers * perWriter, consumed.size());
    assertEquals(Long.valueOf(0), queue.weight());
  }

  /** Weight accounting must stay exact under concurrent adds (it is a shared atomic). */
  @Test
  public void weightMatchesTotalLinesAfterConcurrentAdds() throws Exception {
    FileBasedTaskQueue<LineDelimitedDataSubmissionTask> queue = newQueue(256 * 1024);
    runWriters(queue, 8, 50, 10, 10);
    assertEquals(Long.valueOf(8L * 50 * 10), queue.weight());
  }
}
