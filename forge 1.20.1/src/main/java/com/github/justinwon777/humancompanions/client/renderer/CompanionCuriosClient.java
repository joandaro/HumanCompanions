package com.github.justinwon777.humancompanions.client.renderer;

import com.github.justinwon777.humancompanions.compat.CompanionCurios;
import com.github.justinwon777.humancompanions.entity.AbstractHumanCompanionEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.logging.LogUtils;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import top.theillusivec4.curios.api.CuriosApi;
import top.theillusivec4.curios.api.SlotContext;
import top.theillusivec4.curios.api.client.CuriosRendererRegistry;

import java.util.HashSet;
import java.util.Set;

/** Loaded by CompanionRenderer only when Curios is installed. */
public final class CompanionCuriosClient {
    private static final Logger LOGGER = LogUtils.getLogger();
    // Rendering runs on the client render thread. Retry failed items after a game restart.
    private static final Set<Item> FAILED_RENDERERS = new HashSet<>();

    private CompanionCuriosClient() {}

    public static void addRenderLayer(CompanionRenderer renderer) {
        renderer.addLayer(new CompanionCuriosLayer(renderer));
    }

    private static final class CompanionCuriosLayer extends
            RenderLayer<AbstractHumanCompanionEntity, PlayerModel<AbstractHumanCompanionEntity>> {
        private final CompanionRenderer parent;

        private CompanionCuriosLayer(CompanionRenderer parent) {
            super(parent);
            this.parent = parent;
        }

        @Override
        public void render(PoseStack poseStack, MultiBufferSource buffers, int packedLight,
                           AbstractHumanCompanionEntity companion, float limbSwing,
                           float limbSwingAmount, float partialTicks, float ageInTicks,
                           float netHeadYaw, float headPitch) {
            CuriosApi.getCuriosInventory(companion).ifPresent(inventory ->
                    inventory.getCurios().forEach((identifier, handler) -> {
                        var equipped = handler.getStacks();
                        var cosmetics = handler.getCosmeticStacks();
                        var renderStates = handler.getRenders();

                        for (int index = 0; index < equipped.getSlots(); index++) {
                            boolean visible = index < renderStates.size() && renderStates.get(index);
                            ItemStack stack = index < cosmetics.getSlots()
                                    ? cosmetics.getStackInSlot(index) : ItemStack.EMPTY;
                            boolean cosmetic = !stack.isEmpty();
                            if (!cosmetic && visible) {
                                stack = equipped.getStackInSlot(index);
                            }
                            if (stack.isEmpty() || !CompanionCurios.isApproved(stack)
                                    || FAILED_RENDERERS.contains(stack.getItem())) {
                                continue;
                            }

                            var renderer = CuriosRendererRegistry.getRenderer(stack.getItem());
                            if (renderer.isEmpty()) {
                                continue;
                            }

                            SlotContext context = new SlotContext(identifier, companion, index,
                                    cosmetic, visible);
                            // Use an isolated stack so an item that throws after pushPose()
                            // cannot leave the companion/world's pose stack unbalanced.
                            PoseStack itemPose = new PoseStack();
                            itemPose.last().pose().set(poseStack.last().pose());
                            itemPose.last().normal().set(poseStack.last().normal());
                            try {
                                renderer.get().render(stack, context, itemPose, parent, buffers,
                                        packedLight, limbSwing, limbSwingAmount, partialTicks,
                                        ageInTicks, netHeadYaw, headPitch);
                            } catch (RuntimeException exception) {
                                FAILED_RENDERERS.add(stack.getItem());
                                LOGGER.warn("Skipping companion rendering for Curios item {} until "
                                                + "the game restarts; its renderer threw an exception",
                                        stack.getItem(), exception);
                            }
                        }
                    }));
        }
    }
}
