<template>
  <div v-if="available" class="flex items-center">
    <div v-if="pendingStartMs !== null" class="flex items-center text-success mr-1">
      <p class="text-xs whitespace-nowrap">{{ $strings.LabelSegmentMarking }}</p>
      <span class="material-symbols text-xl cursor-pointer ml-0.5" @click.stop="cancelMarking">close</span>
    </div>
    <span class="material-symbols text-3xl cursor-pointer" :class="pendingStartMs !== null ? 'text-success' : 'text-fg-muted'" @click.stop="toggleMarking">content_cut</span>
    <span class="material-symbols text-3xl text-fg-muted cursor-pointer ml-2" @click.stop="$emit('open')">segment</span>
  </div>
</template>

<script>
import { AbsSegments } from '@/plugins/capacitor/AbsSegments'

export default {
  data() {
    return {
      available: false,
      pendingStartMs: null
    }
  },
  computed: {
    sessionId() {
      return this.$store.getters['getCurrentPlaybackSessionId']
    }
  },
  watch: {
    sessionId() {
      this.pendingStartMs = null
      this.loadAvailability()
    }
  },
  methods: {
    async loadAvailability() {
      try {
        const data = await AbsSegments.getSegments()
        this.available = !!data?.available
      } catch (error) {
        console.error('[SegmentControls] Failed to load availability', error)
        this.available = false
      }
    },
    cancelMarking() {
      this.pendingStartMs = null
    },
    async toggleMarking() {
      let value
      try {
        ;({ value } = await AbsSegments.getCurrentTimeMs())
      } catch (error) {
        console.error('[SegmentControls] Failed to read position', error)
        this.$toast.error(this.$strings.ToastSegmentPositionFailed)
        return
      }
      if (this.pendingStartMs === null) {
        this.pendingStartMs = Math.max(0, value - 1000)
        return
      }
      const startMs = this.pendingStartMs
      this.pendingStartMs = null
      try {
        await AbsSegments.addSegment({ startMs, endMs: value })
      } catch (error) {
        this.$toast.error(this.$strings.ToastSegmentInvalid)
      }
    }
  },
  mounted() {
    this.loadAvailability()
  }
}
</script>
