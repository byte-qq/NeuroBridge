package com.neurobridge.api;

import com.neurobridge.NeuroBridgeMod;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.stats.RecipeBook;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RecipesUpdatedEvent;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Client-only witnesses for one request. No world, recipe or book is cached across requests. */
@Mod.EventBusSubscriber(modid = NeuroBridgeMod.MOD_ID, value = Dist.CLIENT)
public final class CraftCatalog {
    private static final AtomicLong GENERATION = new AtomicLong();

    @SubscribeEvent
    public static void onRecipes(RecipesUpdatedEvent event) {
        GENERATION.incrementAndGet();
    }

    // Integrated server tags can be rebound in place before the client packet.
    @SubscribeEvent
    public static void onTags(TagsUpdatedEvent event) {
        GENERATION.incrementAndGet();
    }

    private final long generation = GENERATION.get();
    private final RecipeManager manager;
    private final ClientLevel level;
    private final RecipeBook book;
    private RecipeBook pinned;
    private final CraftCapture<CraftingRecipe, Ingredient, ItemStack, ResourceLocation> cursor =
            new CraftCapture<>(new Source());

    CraftCatalog(ClientLevel level, LocalPlayer player) {
        this.level = level;
        manager = level.getRecipeManager();
        book = player.getRecipeBook();
    }

    private final class Source implements CraftCapture.Source<CraftingRecipe, Ingredient, ItemStack, ResourceLocation> {
        @Override public List<CraftingRecipe> recipes() {
            return manager.getAllRecipesFor(RecipeType.CRAFTING);
        }

        @Override public void pinUnlocks() {
            pinned = new RecipeBook();
            pinned.copyOverData(book);
        }

        @Override public CraftCapture.Shape<Ingredient> shape(CraftingRecipe recipe) {
            if (!(recipe instanceof ShapedRecipe || recipe instanceof ShapelessRecipe)) return null;
            boolean small = recipe.canCraftInDimensions(2, 2);
            boolean large = recipe.canCraftInDimensions(3, 3);
            if (!small && !large) return null;
            int width = recipe instanceof ShapedRecipe shaped ? shaped.getWidth() : 0;
            return new CraftCapture.Shape<>(small, large, width, recipe.getIngredients());
        }

        @Override public boolean vanilla(Ingredient input) { return input.isVanilla(); }
        @Override public boolean empty(Ingredient input) { return input.isEmpty(); }
        @Override public ItemStack[] expand(Ingredient input) {
            // In 47.4.12 getItems alone can return the array cached before a tag rebind.
            input.checkInvalidation();
            return input.getItems();
        }

        @Override public String id(ItemStack stack) {
            return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        }

        @Override public String tag(Ingredient input) {
            var json = input.toJson();
            var tag = json.isJsonObject() ? json.getAsJsonObject().get("tag") : null;
            return tag == null ? null : tag.getAsString();
        }

        @Override public CraftCapture.Output<ResourceLocation> output(CraftingRecipe recipe) {
            ItemStack result = recipe.getResultItem(level.registryAccess());
            var key = recipe.getId();
            return new CraftCapture.Output<>(key, id(result), result.getCount(), result.getMaxStackSize(),
                    (pinned == null ? book : pinned).contains(key));
        }
    }

    private boolean valid() {
        return generation == GENERATION.get() && !ScriptEngine.get().isAborted();
    }

    CraftCapture.State advance() {
        var state = cursor.slice(ScriptEngine.get().getClientTicks(), System::nanoTime, this::valid).state();
        if (state == CraftCapture.State.COMPLETE) pinned = null;
        return state;
    }

    boolean current(ClientLevel current) {
        return level == current && manager == current.getRecipeManager() && generation == GENERATION.get();
    }

    List<CraftSnapshot.Pattern> patterns() { return cursor.patterns(); }

    boolean sameUnlocks(LocalPlayer player) {
        return player.getRecipeBook() == book && cursor.sameUnlocks(book::contains, this::valid);
    }
}
