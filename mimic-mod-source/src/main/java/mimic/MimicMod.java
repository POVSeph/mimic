package mimic;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.event.player.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.*;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libc.LibCStdlib;

import javax.sound.sampled.*;
import java.io.InputStream;
import java.nio.*;
import java.util.HashMap;
import java.util.Map;

public class MimicMod implements ClientModInitializer {
    static final int PASS_SCORE = 50;
    static final long UNLOCK_MS = 10_000;
    private final Map<String, Long> unlocked = new HashMap<>();
    private volatile boolean busy;

    record Clip16(short[] data, int rate) {}

    @Override
    public void onInitializeClient() {
        AttackBlockCallback.EVENT.register((p, level, hand, pos, dir) -> {
            if (!level.isClientSide) return InteractionResult.PASS;
            var state = level.getBlockState(pos);
            return gate("break" + pos, state.getSoundType().getBreakSound().getLocation(), null);
        });
        UseBlockCallback.EVENT.register((p, level, hand, hit) -> {
            if (!level.isClientSide) return InteractionResult.PASS;
            var state = level.getBlockState(hit.getBlockPos());
            Block b = state.getBlock();
            String id = b instanceof DoorBlock ? "block.wooden_door.open"
                    : b instanceof TrapDoorBlock ? "block.wooden_trapdoor.open"
                    : b instanceof FenceGateBlock ? "block.fence_gate.open"
                    : b instanceof ChestBlock ? "block.chest.open"
                    : b instanceof ButtonBlock ? "block.stone_button.click_on"
                    : b instanceof LeverBlock ? "block.lever.click"
                    : state.getSoundType().getPlaceSound().getLocation().getPath();
            return gate("use" + hit.getBlockPos(), ResourceLocation.withDefaultNamespace(id), null);
        });
        AttackEntityCallback.EVENT.register((p, level, hand, e, hit) ->
                level.isClientSide ? entity("hit", e, "hurt", "ambient") : InteractionResult.PASS);
        UseEntityCallback.EVENT.register((p, level, hand, e, hit) ->
                level.isClientSide ? entity("talk", e, "ambient", "hurt") : InteractionResult.PASS);
        UseItemCallback.EVENT.register((p, level, hand) -> {
            var stack = p.getItemInHand(hand);
            if (!level.isClientSide || stack.isEmpty()) return InteractionResultHolder.pass(stack);
            boolean food = stack.has(net.minecraft.core.component.DataComponents.FOOD);
            var sound = ResourceLocation.withDefaultNamespace(food ? "entity.generic.eat" : "entity.experience_orb.pickup");
            var item = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return gate("item" + item, sound, null) == InteractionResult.PASS
                    ? InteractionResultHolder.pass(stack) : InteractionResultHolder.fail(stack);
        });
    }

    private InteractionResult entity(String action, Entity e, String first, String second) {
        var type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        var a = ResourceLocation.fromNamespaceAndPath(type.getNamespace(), "entity." + type.getPath() + "." + first);
        var b = ResourceLocation.fromNamespaceAndPath(type.getNamespace(), "entity." + type.getPath() + "." + second);
        var sounds = Minecraft.getInstance().getSoundManager();
        var pick = sounds.getSoundEvent(a) != null ? a : sounds.getSoundEvent(b) != null ? b
                : ResourceLocation.withDefaultNamespace("entity.generic.hurt");
        return gate(action + e.getUUID(), pick, null);
    }

    private InteractionResult gate(String key, ResourceLocation id, Object unused) {
        if (unlocked.getOrDefault(key, 0L) > System.currentTimeMillis()) return InteractionResult.PASS;
        if (busy) return InteractionResult.FAIL;
        Clip16 ref = load(id);
        if (ref == null) return InteractionResult.PASS; // silent or unreadable: don't softlock
        busy = true;
        new Thread(() -> challenge(key, id, ref), "mimic").start();
        return InteractionResult.FAIL;
    }

    private Clip16 load(ResourceLocation id) {
        var mc = Minecraft.getInstance();
        var event = mc.getSoundManager().getSoundEvent(id);
        if (event == null) return null;
        var path = event.getSound(RandomSource.create()).getPath();
        try (InputStream in = mc.getResourceManager().open(path); MemoryStack stack = MemoryStack.stackPush()) {
            byte[] bytes = in.readAllBytes();
            ByteBuffer buf = MemoryUtil.memAlloc(bytes.length);
            try {
                buf.put(bytes).flip();
                IntBuffer ch = stack.mallocInt(1), rate = stack.mallocInt(1);
                ShortBuffer pcm = STBVorbis.stb_vorbis_decode_memory(buf, ch, rate);
                if (pcm == null) return null;
                int c = ch.get(0);
                short[] mono = new short[pcm.limit() / c];
                for (int i = 0; i < mono.length; i++) mono[i] = pcm.get(i * c);
                LibCStdlib.free(pcm);
                return new Clip16(mono, rate.get(0));
            } finally {
                MemoryUtil.memFree(buf);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private void challenge(String key, ResourceLocation id, Clip16 ref) {
        try {
            say("§eListen: " + id.getPath());
            play(ref);
            say("§c● NOW! Copy the sound");
            Clip16 mine = record(Math.max(2.0, ref.data().length / (double) ref.rate() + 1));
            int score = Matcher.score(ref.data(), ref.rate(), mine.data(), mine.rate());
            if (score >= PASS_SCORE) {
                Minecraft.getInstance().execute(() -> unlocked.put(key, System.currentTimeMillis() + UNLOCK_MS));
                say("§a" + score + "% - unlocked! Do it now");
            } else {
                say("§c" + score + "% - need " + PASS_SCORE + "%. Try again");
            }
            Thread.sleep(700);
        } catch (Exception e) {
            say("§cMic/audio error: " + e.getMessage());
            try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
        } finally {
            busy = false;
        }
    }

    private void say(String text) {
        var mc = Minecraft.getInstance();
        mc.execute(() -> { if (mc.player != null) mc.player.displayClientMessage(Component.literal(text), true); });
    }

    private void play(Clip16 c) throws Exception {
        var format = new AudioFormat(c.rate(), 16, 1, true, false);
        byte[] out = new byte[c.data().length * 2];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(c.data());
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format);
            line.start();
            line.write(out, 0, out.length);
            line.drain();
        }
        Thread.sleep(200);
    }

    private Clip16 record(double seconds) throws Exception {
        var format = new AudioFormat(44100, 16, 1, true, false);
        byte[] raw = new byte[(int) (44100 * seconds) * 2];
        try (TargetDataLine line = AudioSystem.getTargetDataLine(format)) {
            line.open(format);
            line.start();
            int n = 0;
            while (n < raw.length) n += line.read(raw, n, raw.length - n);
        }
        short[] data = new short[raw.length / 2];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(data);
        return new Clip16(data, 44100);
    }
}
