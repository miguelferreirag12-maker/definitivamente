package com.autoarmorprot.client;

import java.lang.reflect.Method;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.equipment.Equippable;

/**
 * Auto Armor Prot - mod 100% client-side para Minecraft 26.1.2 (Fabric).
 *
 * <p>Ao abrir o inventario (tecla E) em Sobrevivencia/Aventura, analisa as armaduras do
 * inventario/hotbar e equipa a melhor peca de cada slot de armadura:
 *
 * <pre>pontuacao = defesa base + (toughness * 0.5) + (nivel de Protection * 10)</pre>
 *
 * <p>Somente o encantamento Protection conta; qualquer outro encantamento vale 0 ponto.
 *
 * <p>Nomes: o 26.1 e distribuido sem ofuscacao (nao existe Yarn), entao o codigo usa os nomes
 * oficiais da Mojang: DataComponentTypes = DataComponents, EntityAttributes = Attributes,
 * KeyBinding = KeyMapping, PlayerScreenHandler = InventoryMenu, SlotActionType = ContainerInput,
 * clickSlot = handleContainerInput.
 */
public class AutoArmorProtClient implements ClientModInitializer {

    public static final String MOD_ID = "autoarmorprot";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    // Slots do InventoryMenu (PlayerScreenHandler)
    private static final int ARMOR_FIRST_SLOT = 5;      // 5 capacete, 6 peitoral, 7 calca, 8 botas
    private static final int CHEST_MENU_SLOT = 6;
    private static final int INVENTORY_FIRST_SLOT = 9;  // 9..35 inventario principal
    private static final int INVENTORY_LAST_SLOT = 44;  // 36..44 hotbar
    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    // Formula de pontuacao
    private static final double TOUGHNESS_WEIGHT = 0.5;
    private static final double PROTECTION_WEIGHT = 10.0;

    // Anti-kick: 3 ticks (150 ms) depois de cada troca
    private static final int COOLDOWN_TICKS = 3;
    // Trava de seguranca: se o servidor rejeitar as trocas, nao fica tentando para sempre
    private static final int MAX_SWAPS_PER_OPENING = 8;

    private static KeyMapping toggleKey;
    private static ContainerClicker clicker;
    private static boolean enabled = true;
    private static int cooldown = 0;
    private static int swapsThisOpening = 0;

    @Override
    public void onInitializeClient() {
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main"));

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key." + MOD_ID + ".toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                category));

        try {
            clicker = ContainerClicker.create();
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.error("[{}] Nao encontrei o metodo de clique de inventario desta versao do "
                    + "Minecraft; o auto-equip ficara desativado.", MOD_ID, e);
        }

        ClientTickEvents.END_CLIENT_TICK.register(AutoArmorProtClient::onEndClientTick);
    }

    private static void onEndClientTick(Minecraft client) {
        // Tecla H: liga/desliga o mod
        while (toggleKey.consumeClick()) {
            enabled = !enabled;
            cooldown = 0;
            showStatus(client);
        }

        // So age com a tela do inventario do jogador aberta
        if (!(client.screen instanceof InventoryScreen)) {
            cooldown = 0;
            swapsThisOpening = 0;
            return;
        }

        LocalPlayer player = client.player;
        MultiPlayerGameMode gameMode = client.gameMode;
        if (!enabled || clicker == null || player == null || gameMode == null) {
            return;
        }
        // Somente Sobrevivencia/Aventura
        if (player.isCreative() || player.isSpectator()) {
            return;
        }

        if (cooldown > 0) {
            cooldown--;
            return;
        }
        if (swapsThisOpening >= MAX_SWAPS_PER_OPENING) {
            return;
        }

        try {
            if (equipBestArmor(gameMode, player)) {
                cooldown = COOLDOWN_TICKS;
                swapsThisOpening++;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.error("[{}] Erro ao trocar armadura; mod desativado ate religar com a tecla H.",
                    MOD_ID, e);
            enabled = false;
        }
    }

    /** Mensagem discreta na Action Bar avisando se o mod foi ativado ou desativado. */
    private static void showStatus(Minecraft client) {
        if (client.player == null) {
            return;
        }
        Component message = Component
                .translatable(enabled ? "message.autoarmorprot.enabled" : "message.autoarmorprot.disabled")
                .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.RED);
        client.gui.setOverlayMessage(message, false);
    }

    /**
     * Procura, slot de armadura por slot de armadura, uma peca melhor no inventario/hotbar e faz
     * UMA troca por chamada.
     *
     * @return true se fez uma troca (o chamador entao aplica o cooldown)
     */
    private static boolean equipBestArmor(MultiPlayerGameMode gameMode, LocalPlayer player)
            throws ReflectiveOperationException {
        AbstractContainerMenu menu = player.containerMenu;
        if (menu != player.inventoryMenu || menu.slots.size() <= INVENTORY_LAST_SLOT) {
            return false;
        }
        // Se o jogador estiver segurando algo com o mouse, espera ele soltar
        if (!menu.getCarried().isEmpty()) {
            return false;
        }

        for (int i = 0; i < ARMOR_SLOTS.length; i++) {
            EquipmentSlot equipmentSlot = ARMOR_SLOTS[i];
            int armorMenuSlot = ARMOR_FIRST_SLOT + i;
            Slot armorSlot = menu.getSlot(armorMenuSlot);
            ItemStack equipped = armorSlot.getItem();

            // Protecao de Elytra: nunca substitui o peitoral se for uma Elytra
            if (armorMenuSlot == CHEST_MENU_SLOT && equipped.is(Items.ELYTRA)) {
                continue;
            }
            // Peca que nao pode ser retirada (ex.: Maldicao de Vinculacao)
            if (!equipped.isEmpty() && !armorSlot.mayPickup(player)) {
                continue;
            }

            // Slot vazio vale 0: so equipa peca com pontuacao maior que 0
            double bestScore = equipped.isEmpty() ? 0.0 : armorScore(equipped, equipmentSlot);
            int bestSlot = -1;

            for (int slotIndex = INVENTORY_FIRST_SLOT; slotIndex <= INVENTORY_LAST_SLOT; slotIndex++) {
                ItemStack candidate = menu.getSlot(slotIndex).getItem();
                if (candidate.isEmpty() || candidate.is(Items.ELYTRA)) {
                    continue;
                }
                Equippable equippable = candidate.get(DataComponents.EQUIPPABLE);
                if (equippable == null || equippable.slot() != equipmentSlot) {
                    continue;
                }
                if (!armorSlot.mayPlace(candidate)) {
                    continue;
                }

                double score = armorScore(candidate, equipmentSlot);
                if (score > bestScore) {
                    bestScore = score;
                    bestSlot = slotIndex;
                }
            }

            if (bestSlot < 0) {
                continue;
            }

            int containerId = menu.containerId;
            if (equipped.isEmpty()) {
                // Slot de armadura vazio: shift+clique na peca do inventario
                clicker.quickMove(gameMode, containerId, bestSlot, player);
            } else {
                // Troca em 3 passos
                clicker.pickup(gameMode, containerId, bestSlot, player);      // 1) pega a peca nova
                clicker.pickup(gameMode, containerId, armorMenuSlot, player); // 2) troca com a equipada
                clicker.pickup(gameMode, containerId, bestSlot, player);      // 3) devolve a antiga
            }
            return true;
        }
        return false;
    }

    /** pontuacao = defesa base + (toughness * 0.5) + (nivel de Protection * 10). */
    private static double armorScore(ItemStack stack, EquipmentSlot slot) {
        double defense = attributeTotal(stack, Attributes.ARMOR, slot);
        double toughness = attributeTotal(stack, Attributes.ARMOR_TOUGHNESS, slot);
        int protection = protectionLevel(stack);
        return defense + toughness * TOUGHNESS_WEIGHT + protection * PROTECTION_WEIGHT;
    }

    /** Soma os modificadores ADD_VALUE do atributo (componente ATTRIBUTE_MODIFIERS) validos para o slot. */
    private static double attributeTotal(ItemStack stack, Holder<Attribute> attribute, EquipmentSlot slot) {
        ItemAttributeModifiers modifiers = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
        if (modifiers == null) {
            return 0.0;
        }
        double total = 0.0;
        for (ItemAttributeModifiers.Entry entry : modifiers.modifiers()) {
            if (entry.modifier().operation() != AttributeModifier.Operation.ADD_VALUE) {
                continue;
            }
            if (!entry.attribute().equals(attribute) || !entry.slot().test(slot)) {
                continue;
            }
            total += entry.modifier().amount();
        }
        return total;
    }

    /** Nivel de Protection (componente ENCHANTMENTS). Os demais encantamentos sao ignorados. */
    private static int protectionLevel(ItemStack stack) {
        ItemEnchantments enchantments = stack.get(DataComponents.ENCHANTMENTS);
        if (enchantments == null || enchantments.isEmpty()) {
            return 0;
        }
        for (Holder<Enchantment> enchantment : enchantments.keySet()) {
            if (enchantment.is(Enchantments.PROTECTION)) {
                return enchantments.getLevel(enchantment);
            }
        }
        return 0;
    }

    /**
     * Envia cliques de inventario pelo MultiPlayerGameMode (pacote de clique real).
     *
     * <p>O 26.1 renomeou ClickType para ContainerInput e handleInventoryMouseClick para
     * handleContainerInput, e as fontes divergem sobre em qual patch cada nome vale. Este wrapper
     * resolve os nomes uma vez, na inicializacao, e usa o que existir na versao em execucao.
     */
    private static final class ContainerClicker {
        private static final String[] INPUT_TYPES = {
                "net.minecraft.world.inventory.ContainerInput",
                "net.minecraft.world.inventory.ClickType"
        };
        private static final String[] CLICK_METHODS = {
                "handleContainerInput",
                "handleInventoryMouseClick"
        };

        private final Method method;
        private final Object pickup;
        private final Object quickMove;

        private ContainerClicker(Method method, Object pickup, Object quickMove) {
            this.method = method;
            this.pickup = pickup;
            this.quickMove = quickMove;
        }

        static ContainerClicker create() throws ReflectiveOperationException {
            Class<?> inputType = null;
            for (String className : INPUT_TYPES) {
                try {
                    inputType = Class.forName(className);
                    break;
                } catch (ClassNotFoundException ignored) {
                    // tenta o proximo nome
                }
            }
            if (inputType == null) {
                throw new ClassNotFoundException(INPUT_TYPES[0]);
            }

            Method found = null;
            for (String methodName : CLICK_METHODS) {
                try {
                    found = MultiPlayerGameMode.class.getMethod(
                            methodName, int.class, int.class, int.class, inputType, Player.class);
                    break;
                } catch (NoSuchMethodException ignored) {
                    // tenta o proximo nome
                }
            }
            if (found == null) {
                throw new NoSuchMethodException(CLICK_METHODS[0]);
            }

            Object pickupValue = inputType.getField("PICKUP").get(null);
            Object quickMoveValue = inputType.getField("QUICK_MOVE").get(null);
            return new ContainerClicker(found, pickupValue, quickMoveValue);
        }

        /** Clique esquerdo normal (PICKUP). */
        void pickup(MultiPlayerGameMode gameMode, int containerId, int slot, Player player)
                throws ReflectiveOperationException {
            method.invoke(gameMode, containerId, slot, 0, pickup, player);
        }

        /** Shift + clique esquerdo (QUICK_MOVE). */
        void quickMove(MultiPlayerGameMode gameMode, int containerId, int slot, Player player)
                throws ReflectiveOperationException {
            method.invoke(gameMode, containerId, slot, 0, quickMove, player);
        }
    }
}
