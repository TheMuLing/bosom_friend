package dev.bosomfriend.registry

import dev.bosomfriend.BosomFriend
import dev.bosomfriend.entity.FriendEntity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.MobCategory
import net.minecraftforge.registries.DeferredRegister
import net.minecraftforge.registries.ForgeRegistries
import net.minecraftforge.registries.RegistryObject

/** 实体注册。保底角色固定 id `bosom_friend:friend`（决策 4）。 */
object ModEntities {
    val ENTITIES: DeferredRegister<EntityType<*>> =
        DeferredRegister.create(ForgeRegistries.ENTITY_TYPES, BosomFriend.MOD_ID)

    val FRIEND: RegistryObject<EntityType<FriendEntity>> = ENTITIES.register("friend") {
        EntityType.Builder.of({ type, level -> FriendEntity.of(type, level) }, MobCategory.CREATURE)
            .sized(0.6f, 1.8f)
            .clientTrackingRange(10)
            .build("friend")
    }
}
