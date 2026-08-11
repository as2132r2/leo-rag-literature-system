<script setup lang="ts">
const { userInfo } = storeToRefs(useAuthStore());
</script>

<template>
  <!-- 验收时隐藏组织标签内容，显示简洁的用户信息 -->
  <NSpin :show="false">
    <div class="flex-cc">
      <NCard class="min-h-400px min-w-600px w-50vw card-wrapper" :segmented="{ content: true, footer: 'soft' }">
        <template #header>
          <div class="flex items-center gap-4">
            <NAvatar size="large">
              <icon-solar:user-circle-linear class="text-icon-large" />
            </NAvatar>
            <div>{{ userInfo.username }}</div>
          </div>
        </template>
        <NScrollbar class="max-h-60vh">
          <div class="flex flex-wrap gap-4 p-4">
          </div>
        </NScrollbar>
      </NCard>
    </div>
  </NSpin>
</template>

<style scoped lang="scss">
:deep(.n-card__content) {
  flex: none !important;
  height: fit-content;
}
</style>
