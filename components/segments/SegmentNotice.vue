<template>
  <div v-if="mode" class="fixed left-0 right-0 z-50 flex justify-center pointer-events-none" :style="{ bottom: '9rem' }">
    <div class="flex items-center rounded-full bg-primary border border-border shadow-lg px-4 py-2 pointer-events-auto">
      <p class="text-sm text-fg">{{ mode === 'skipped' ? $strings.ToastSegmentSkipped : $strings.LabelInsideSkipSegment }}</p>
      <button class="ml-3 text-sm font-semibold text-success uppercase" @click.stop="onAction">{{ mode === 'skipped' ? $strings.ButtonUndoSkip : $strings.ButtonSkipSegment }}</button>
    </div>
  </div>
</template>

<script>
import { AbsSegments } from '@/plugins/capacitor/AbsSegments'

export default {
  data() {
    return {
      // null | 'skipped' | 'inside'
      mode: null,
      insideSegmentId: null,
      skippedTimeout: null
    }
  },
  computed: {
    sessionId() {
      return this.$store.getters['getCurrentPlaybackSessionId']
    }
  },
  watch: {
    sessionId() {
      this.reset()
      this.loadInsideState()
    }
  },
  methods: {
    reset() {
      clearTimeout(this.skippedTimeout)
      this.insideSegmentId = null
      this.mode = null
    },
    async loadInsideState() {
      try {
        const data = await AbsSegments.getSegments()
        this.onInsideSegment({ segmentId: data?.insideSegmentId })
      } catch (error) {
        console.error('[SegmentNotice] Failed to load state', error)
      }
    },
    updateMode() {
      this.mode = this.insideSegmentId ? 'inside' : null
    },
    onSegmentSkipped() {
      clearTimeout(this.skippedTimeout)
      this.mode = 'skipped'
      this.skippedTimeout = setTimeout(() => this.updateMode(), 5000)
    },
    onInsideSegment(data) {
      this.insideSegmentId = data?.segmentId || null
      // Keep the undo banner visible until its timeout ends
      if (this.mode !== 'skipped') this.updateMode()
    },
    async onAction() {
      try {
        if (this.mode === 'skipped') {
          await AbsSegments.undoLastSkip()
          clearTimeout(this.skippedTimeout)
          this.updateMode()
        } else {
          await AbsSegments.skipCurrentSegment()
        }
      } catch (error) {
        console.error('[SegmentNotice] Action failed', error)
      }
    }
  },
  async mounted() {
    this.loadInsideState()
    this.onSegmentSkippedListener = await AbsSegments.addListener('onSegmentSkipped', this.onSegmentSkipped)
    this.onInsideSegmentListener = await AbsSegments.addListener('onInsideSegment', this.onInsideSegment)
  },
  beforeDestroy() {
    this.onSegmentSkippedListener?.remove()
    this.onInsideSegmentListener?.remove()
    clearTimeout(this.skippedTimeout)
  }
}
</script>
