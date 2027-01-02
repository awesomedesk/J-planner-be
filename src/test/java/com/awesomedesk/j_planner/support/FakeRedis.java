package com.awesomedesk.j_planner.support;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 테스트 안에서만 도는 가짜 Redis (127.0.0.1의 빈 포트). 장애를 마음대로 만든다 (#333).
 * 세션·요청 제한이 쓰는 명령만 안다. 만료는 기록만 하고 지우지 않는다.
 */
public class FakeRedis implements AutoCloseable {

    /** ISO-8859-1 문자열 = 바이트 그대로 */
    private final Map<String, Object> data = new ConcurrentHashMap<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final int port;
    private volatile ServerSocket server;
    /** 앞으로 답할 명령 수. 0이면 답하지 않는다 */
    private int answersLeft = Integer.MAX_VALUE;
    private int answered;

    public FakeRedis() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        port = server.getLocalPort();
        accept(server);
    }

    public int port() {
        return port;
    }

    /** 명령 {@code count}개에만 더 답하고, 그 뒤로는 연결을 둔 채 답하지 않는다. 밀린 명령은 다시 답하게 하면 순서대로 답한다 */
    public synchronized void answerOnly(int count) {
        answersLeft = count;
        answered = 0;
        notifyAll();
    }

    public synchronized void answerAll() {
        answerOnly(Integer.MAX_VALUE);
    }

    /** {@link #answerOnly} 뒤로 답한 명령 수 */
    public synchronized int answered() {
        return answered;
    }

    /** 데이터를 모두 지운다 */
    public void clear() {
        data.clear();
    }

    /** 프로세스가 꺼진 것처럼: 연결을 모두 끊고 새 연결은 거절 */
    public void stop() throws IOException {
        server.close();
        for (Socket client : clients) {
            client.close();
        }
    }

    /** 같은 포트로 다시 켠다. 데이터는 그대로 */
    public void start() throws IOException {
        ServerSocket next = new ServerSocket();
        next.setReuseAddress(true);
        next.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
        server = next;
        accept(next);
    }

    @Override
    public void close() throws IOException {
        stop();
    }

    private void accept(ServerSocket from) {
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Socket client = from.accept();
                    clients.add(client);
                    Thread.ofVirtual().start(() -> serve(client));
                }
            } catch (IOException closed) {
                // stop()
            }
        });
    }

    private void serve(Socket client) {
        try (client) {
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = new BufferedOutputStream(client.getOutputStream());
            while (true) {
                List<String> command = read(in);
                awaitTurn();
                if (command.getFirst().toUpperCase().endsWith("SUBSCRIBE")) { // 채널마다 따로 답한다
                    for (int i = 1; i < command.size(); i++) {
                        write(out, List.of(command.getFirst().toLowerCase(), command.get(i), (long) i));
                    }
                } else {
                    write(out, reply(command));
                }
                out.flush();
            }
        } catch (IOException | InterruptedException disconnected) {
            // 끊긴 연결
        } finally {
            clients.remove(client);
        }
    }

    private synchronized void awaitTurn() throws InterruptedException {
        while (answersLeft <= 0) {
            wait();
        }
        answersLeft--;
        answered++;
    }

    private static List<String> read(InputStream in) throws IOException {
        int count = Integer.parseInt(line(in).substring(1));
        List<String> parts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = Integer.parseInt(line(in).substring(1));
            parts.add(new String(in.readNBytes(length), StandardCharsets.ISO_8859_1));
            line(in);
        }
        return parts;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int c = in.read(); c != '\r'; c = in.read()) {
            if (c < 0) {
                throw new EOFException();
            }
            text.append((char) c);
        }
        in.read();
        return text.toString();
    }

    private static final Object OK = new Object();

    private synchronized Object reply(List<String> c) {
        String key = c.size() > 1 ? c.get(1) : null;
        return switch (c.getFirst().toUpperCase()) {
            case "PING" -> "PONG";
            case "AUTH", "SELECT", "CLIENT" -> OK; // AUTH: 비밀번호를 건 환경(qa-env.sh)에서도 연결되게. 값은 확인하지 않는다
            case "INFO" -> "redis_version:8.2.0\r\n";
            case "HSET", "HMSET" -> {
                for (int i = 2; i < c.size(); i += 2) {
                    hash(key).put(c.get(i), c.get(i + 1));
                }
                yield c.getFirst().equalsIgnoreCase("HMSET") ? OK : (Object) 1L;
            }
            case "HGETALL" -> {
                List<Object> all = new ArrayList<>();
                if (data.containsKey(key)) {
                    hash(key).forEach((field, value) -> all.addAll(List.of(field, value)));
                }
                yield all;
            }
            case "PUBLISH" -> 0L;
            case "HEXISTS" -> data.containsKey(key) && hash(key).containsKey(c.get(2)) ? 1L : 0L;
            case "SADD" -> set(key).addAll(c.subList(2, c.size())) ? 1L : 0L;
            case "SREM" -> data.containsKey(key) && set(key).removeAll(c.subList(2, c.size())) ? 1L : 0L;
            case "SMEMBERS" -> data.containsKey(key) ? List.copyOf(set(key)) : List.of();
            case "DEL", "UNLINK" -> c.subList(1, c.size()).stream().filter(k -> data.remove(k) != null).count();
            case "EXISTS" -> data.containsKey(key) ? 1L : 0L;
            case "SET", "SETEX", "PSETEX" -> {
                data.put(key, c.getLast());
                yield OK;
            }
            case "APPEND" -> (long) data.merge(key, c.get(2), (a, b) -> a + "" + b).toString().length();
            case "INCR" -> Long.parseLong(data.merge(key, "1", (a, b) -> String.valueOf(Long.parseLong((String) a) + 1)).toString());
            case "EXPIRE", "PEXPIRE", "EXPIREAT", "PEXPIREAT", "PERSIST" -> data.containsKey(key) ? 1L : 0L;
            case "TTL", "PTTL" -> data.containsKey(key) ? -1L : -2L;
            default -> new IllegalArgumentException("ERR unknown command '" + c.getFirst() + "'"); // HELLO 포함 → RESP2로 말한다
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> hash(String key) {
        return (Map<String, String>) data.computeIfAbsent(key, k -> new LinkedHashMap<String, String>());
    }

    @SuppressWarnings("unchecked")
    private Set<String> set(String key) {
        return (Set<String>) data.computeIfAbsent(key, k -> new LinkedHashSet<String>());
    }

    private static void write(OutputStream out, Object value) throws IOException {
        if (value == OK) {
            out.write("+OK\r\n".getBytes(StandardCharsets.ISO_8859_1));
        } else if (value instanceof Long number) {
            out.write((":" + number + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        } else if (value instanceof IllegalArgumentException error) {
            out.write(("-" + error.getMessage() + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        } else if (value instanceof List<?> list) {
            out.write(("*" + list.size() + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            for (Object item : list) {
                write(out, item);
            }
        } else {
            byte[] bytes = value.toString().getBytes(StandardCharsets.ISO_8859_1);
            out.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(bytes);
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
