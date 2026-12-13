<script setup lang="ts">
import type { Review } from "../types";
defineProps<{ latest: Review }>();
defineEmits<{ resolve: [keepDraft: boolean] }>();
</script>
<template>
  <div class="note-conflict" role="alert">
    <p>评分或短评已在其他页面更改，本次操作未生效。</p>
    <p v-if="latest.stars" class="saved-note">
      最新评分 {{ latest.stars }} 星 · {{ latest.body || "没有短评" }}
    </p>
    <p v-else>这条观影记录已被删除。</p>
    <div class="editor-actions">
      <button type="button" class="text-link" @click="$emit('resolve', false)">
        使用最新记录
      </button>
      <button type="button" class="text-link" @click="$emit('resolve', true)">
        保留我的草稿
      </button>
    </div>
    <p class="muted small">保留草稿后，需再次保存才会更新记录。</p>
  </div>
</template>
