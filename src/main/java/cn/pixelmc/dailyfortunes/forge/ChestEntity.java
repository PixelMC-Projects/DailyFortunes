package cn.pixelmc.dailyfortunes.forge;

import cn.pixelmc.dailyfortunes.DailyFortunes;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.UUID;

/**
 * Compatibility stub retained so existing placed collection_chest blocks load cleanly without
 * missing-block-entity warnings. The in-world floating slip renderer has been retired.
 */
public final class ChestEntity extends BlockEntity {
    public UUID owner;
    public String display = "";

    public ChestEntity(BlockPos p, BlockState s) {
        super(DailyFortunes.CHEST_ENTITY.get(), p, s);
    }

    @Override
    protected void saveAdditional(CompoundTag t) {
        super.saveAdditional(t);
        if (owner != null) t.putUUID("Owner", owner);
        if (!display.isEmpty()) t.putString("Display", display);
    }

    @Override
    public void load(CompoundTag t) {
        super.load(t);
        owner = t.hasUUID("Owner") ? t.getUUID("Owner") : null;
        display = t.getString("Display");
        if (display.length() > 16384) display = "";
    }

    public void changed() {
        setChanged();
    }
}
