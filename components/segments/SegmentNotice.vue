<template>
  <div v-if="mode" class="fixed left-0 right-0 z-50 flex justify-center pointer-events-none" :style="{ bottom: bottom }">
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
      skippedTimeout: null,
      bottom: '9rem',
      layoutTimeout: null
    }
  },
  computed: {
    isFullscreen() {
      return this.$store.state.playerIsFullscreen
    },
    sessionId() {
      return this.$store.getters['getCurrentPlaybackSessionId']
    }
  },
  watch: {
    mode() {
      this.scheduleUpdateBottom()
    },
    isFullscreen() {
      this.scheduleUpdateBottom()
    },
    sessionId() {
      this.reset()
      this.loadInsideState()
    }
  },
  methods: {
    scheduleUpdateBottom() {
      this.$nextTick(() => this.updateBottom())
      // Fullscreen player animates its layout; measure again once it settled
      clearTimeout(this.layoutTimeout)
      this.layoutTimeout = setTimeout(() => this.updateBottom(), 400)
    },
    updateBottom() {
      const fallback = '9rem'
      if (!this.mode || !this.isFullscreen) {
        this.bottom = fallback
        return
      }
      // Chapter track (with time labels) and optional total track (with time labels)
      const tops = ['#playerTrack', '#streamContainer .total-track']
        .map((selector) => document.querySelector(selector))
        .filter((el) => el)
        .map((el) => el.getBoundingClientRect())
        .filter((rect) => rect.height > 0)
        .map((rect) => rect.top)
      if (!tops.length) {
        this.bottom = fallback
        return
      }
      const gap = 0.5 * parseFloat(getComputedStyle(document.documentElement).fontSize || 16)
      this.bottom = `${Math.max(0, Math.round(window.innerHeight - Math.min(...tops) + gap))}px`
    },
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
    window.addEventListener('resize', this.scheduleUpdateBottom)
    window.addEventListener('orientationchange', this.scheduleUpdateBottom)
    this.loadInsideState()
    this.onSegmentSkippedListener = await AbsSegments.addListener('onSegmentSkipped', this.onSegmentSkipped)
    this.onInsideSegmentListener = await AbsSegments.addListener('onInsideSegment', this.onInsideSegment)
  },
  beforeDestroy() {
    window.removeEventListener('resize', this.scheduleUpdateBottom)
    window.removeEventListener('orientationchange', this.scheduleUpdateBottom)
    clearTimeout(this.layoutTimeout)
    this.onSegmentSkippedListener?.remove()
    this.onInsideSegmentListener?.remove()
    clearTimeout(this.skippedTimeout)
  }
}
</script>
