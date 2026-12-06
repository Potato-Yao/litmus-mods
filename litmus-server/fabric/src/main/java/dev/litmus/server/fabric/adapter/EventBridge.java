package dev.litmus.server.fabric.adapter;

import dev.litmus.server.protocol.v1.BotEvent;
import dev.litmus.server.protocol.v1.BotEventBatch;
import dev.litmus.server.protocol.v1.BotEventType;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;

/**
 * Captures asynchronous Minecraft events for active fake players and drains them per tick.
 */
public final class EventBridge {
    private final ConcurrentHashMap<Integer, ConcurrentLinkedQueue<BotEvent>> queues = new ConcurrentHashMap<>();
    private final Function<UUID, Integer> botIdLookup;

    public EventBridge(Function<UUID, Integer> botIdLookup) {
        this.botIdLookup = botIdLookup;
    }

    public void registerFabricListeners() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            Integer botId = botIdLookup.apply(entity.getUUID());
            if (botId == null) {
                return true;
            }
            BotEvent.Builder ev = BotEvent.newBuilder()
                    .setType(BotEventType.BOT_EVENT_DAMAGE_TAKEN)
                    .setSource(source.getMsgId())
                    .setAmount(amount);
            if (source.getSourcePosition() != null) {
                ev.setDirX(source.getSourcePosition().x - entity.getX())
                        .setDirY(source.getSourcePosition().y - entity.getY())
                        .setDirZ(source.getSourcePosition().z - entity.getZ());
            }
            push(botId, ev.build());
            return true;
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            Integer botId = botIdLookup.apply(entity.getUUID());
            if (botId != null) {
                push(botId, BotEvent.newBuilder()
                        .setType(BotEventType.BOT_EVENT_DEATH)
                        .setSource(damageSource.getMsgId())
                        .build());
            }
        });

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            Integer botId = botIdLookup.apply(newPlayer.getUUID());
            if (botId != null) {
                push(botId, BotEvent.newBuilder()
                        .setType(BotEventType.BOT_EVENT_RESPAWN)
                        .setSuccess(true)
                        .build());
            }
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            String text = message.signedContent();
            for (Integer botId : queues.keySet()) {
                push(botId, BotEvent.newBuilder()
                        .setType(BotEventType.BOT_EVENT_CHAT_RECEIVED)
                        .setSource(sender.getGameProfile().getName())
                        .setMessage(text)
                        .build());
            }
        });
    }

    public void initBotQueue(int botId) {
        queues.computeIfAbsent(botId, k -> new ConcurrentLinkedQueue<>());
    }

    public void removeBotQueue(int botId) {
        queues.remove(botId);
    }

    public void push(int botId, BotEvent event) {
        ConcurrentLinkedQueue<BotEvent> q = queues.get(botId);
        if (q != null) {
            q.add(event);
        }
    }

    public List<BotEventBatch> drain(long serverTick) {
        List<BotEventBatch> batches = new ArrayList<>();
        for (Map.Entry<Integer, ConcurrentLinkedQueue<BotEvent>> entry : queues.entrySet()) {
            ConcurrentLinkedQueue<BotEvent> q = entry.getValue();
            if (q.isEmpty()) {
                continue;
            }
            BotEventBatch.Builder batch = BotEventBatch.newBuilder()
                    .setServerTick(serverTick)
                    .setBotId(entry.getKey());
            BotEvent ev;
            while ((ev = q.poll()) != null) {
                batch.addEvents(ev);
            }
            if (batch.getEventsCount() > 0) {
                batches.add(batch.build());
            }
        }
        return batches;
    }
}
