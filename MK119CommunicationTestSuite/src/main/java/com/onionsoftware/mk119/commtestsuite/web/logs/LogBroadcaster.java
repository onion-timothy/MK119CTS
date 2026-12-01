package com.onionsoftware.mk119.commtestsuite.web.logs;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * {@link WebRealtimeAppender} 가 받은 로그를 STOMP {@code /topic/logs} 로 흘려보내는 bridge.
 */
@Component
public class LogBroadcaster {

    public static final String TOPIC = "/topic/logs";

    /** 대시보드가 처음 열릴 때 보여 줄 WARN·ERROR 줄 수. */
    private static final int KEEP_WARNINGS = 100;
    /** 한 줄로 줄인 메시지의 최대 길이. */
    private static final int MAX_MESSAGE = 300;
    /** 최근 WARN·ERROR. 메시지는 첫 줄만 둔다 — 스택 트레이스까지 들고 있을 이유가 없다. */
    private final Deque<LogEvent> recentWarnings = new ArrayDeque<>();

    private final SimpMessagingTemplate messagingTemplate;

    public LogBroadcaster(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    @PostConstruct
    void register() {
        WebRealtimeAppender.bind(this);
    }

    public void broadcast(LogEvent event) {
        remember(event);
        messagingTemplate.convertAndSend(TOPIC, event);
    }

    private void remember(LogEvent event) {
        String level = event.getLevel();
        if (!"WARN".equals(level) && !"ERROR".equals(level)) return;
        String message = event.getMessage() == null ? "" : event.getMessage();
        int nl = message.indexOf('\n');
        if (nl >= 0) message = message.substring(0, nl);
        if (message.length() > MAX_MESSAGE) message = message.substring(0, MAX_MESSAGE) + "…";
        LogEvent line = new LogEvent(event.getTimestamp(), level, event.getSubject(), message);
        synchronized (recentWarnings) {
            recentWarnings.addFirst(line);
            while (recentWarnings.size() > KEEP_WARNINGS) recentWarnings.removeLast();
        }
    }

    /** 최근 WARN·ERROR, 새 것부터 최대 limit 줄. */
    public List<LogEvent> recentWarnings(int limit) {
        List<LogEvent> out = new ArrayList<>();
        synchronized (recentWarnings) {
            Iterator<LogEvent> it = recentWarnings.iterator();
            while (it.hasNext() && out.size() < limit) out.add(it.next());
        }
        return out;
    }
}
