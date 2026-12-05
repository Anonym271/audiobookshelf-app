<template>
  <modals-modal v-model="show" :width="400" height="100%">
    <template #outer>
      <div class="absolute top-11 left-4 z-40">
        <p class="text-white text-2xl truncate">{{ $strings.HeaderSkipSegments }}</p>
      </div>
    </template>
    <div class="w-full h-full overflow-hidden absolute top-0 left-0 flex items-center justify-center" @click="show = false">
      <div class="w-full rounded-lg bg-primary border border-border overflow-y-auto overflow-x-hidden relative mt-16" style="max-height: 80vh" @click.stop.prevent>
        <div v-for="segment in displaySegments" :key="segment.id" class="px-4 py-3 border-b border-fg/10">
          <div class="flex items-center">
            <p class="font-mono text-base">{{ formatMs(segment.startMs) }} – {{ formatMs(segment.endMs) }}</p>
            <div class="flex-grow" />
            <p class="font-mono text-sm text-fg-muted">{{ formatMs(segment.endMs - segment.startMs) }}</p>
            <span class="material-symbols text-2xl text-error cursor-pointer ml-3" @click.stop="deleteSegment(segment)">delete</span>
          </div>
          <div v-for="edge in ['start', 'end']" :key="edge" class="flex items-center mt-2">
            <p class="text-sm text-fg-muted w-12">{{ edge === 'start' ? $strings.LabelSegmentStart : $strings.LabelSegmentEnd }}</p>
            <button v-for="step in steps" :key="step.delta" class="px-2 py-1 mr-1 rounded bg-fg/10 text-sm font-mono" @click.stop="nudge(segment, edge, step.delta)">{{ step.label }}</button>
          </div>
          <div class="flex items-center mt-3">
            <button class="flex items-center px-3 py-1 mr-2 rounded bg-fg/10 text-sm" @click.stop="togglePreview(segment, 'segment')">
              <span class="material-symbols text-lg mr-1">{{ isPreviewing(segment, 'segment') ? 'stop' : 'play_arrow' }}</span>
              {{ $strings.ButtonPreviewSegment }}
            </button>
            <button class="flex items-center px-3 py-1 rounded bg-fg/10 text-sm" @click.stop="togglePreview(segment, 'transition')">
              <span class="material-symbols text-lg mr-1">{{ isPreviewing(segment, 'transition') ? 'stop' : 'play_arrow' }}</span>
              {{ $strings.ButtonPreviewTransition }}
            </button>
          </div>
        </div>
        <div v-if="!segments.length" class="flex h-32 items-center justify-center px-4">
          <p class="text-lg text-center">{{ $strings.MessageNoSkipSegments }}</p>
        </div>
      </div>
    </div>
  </modals-modal>
</template>

<script>
import { AbsSegments } from '@/plugins/capacitor/AbsSegments'

export default {
  props: {
    value: Boolean
  },
  data() {
    return {
      segments: [],
      pendingDeltas: {},
      queue: [],
      processing: false,
      epoch: 0,
      // { id, kind: 'segment' | 'transition' } while a preview runs
      preview: null,
      steps: [
        { label: '−1s', delta: -1000 },
        { label: '−0.1', delta: -100 },
        { label: '+0.1', delta: 100 },
        { label: '+1s', delta: 1000 }
      ]
    }
  },
  computed: {
    show: {
      get() {
        return this.value
      },
      set(val) {
        this.$emit('input', val)
      }
    },
    sessionId() {
      return this.$store.getters['getCurrentPlaybackSessionId']
    },
    displaySegments() {
      return this.segments.map((seg) => this.withPending(seg))
    }
  },
  watch: {
    show(newVal) {
      this.resetQueue()
      if (newVal) {
        this.preview = null
        this.loadSegments()
      }
    },
    sessionId() {
      // Native preview state can be dropped on session change without onPreviewEnded
      this.resetQueue()
      this.preview = null
      this.loadSegments()
    }
  },
  methods: {
    formatMs(ms) {
      const total = Math.max(0, Math.round(ms / 100))
      const tenths = total % 10
      const secs = Math.floor(total / 10) % 60
      const mins = Math.floor(total / 600) % 60
      const hours = Math.floor(total / 36000)
      const pad = (n) => String(n).padStart(2, '0')
      if (hours > 0) return `${hours}:${pad(mins)}:${pad(secs)}.${tenths}`
      return `${mins}:${pad(secs)}.${tenths}`
    },
    async loadSegments() {
      try {
        const data = await AbsSegments.getSegments()
        this.segments = data?.segments || []
      } catch (error) {
        console.error('[SegmentsModal] Failed to load segments', error)
      }
    },
    withPending(seg) {
      const d = this.pendingDeltas[seg.id]
      return d ? { ...seg, startMs: seg.startMs + d.start, endMs: seg.endMs + d.end } : seg
    },
    nudge(segment, edge, deltaMs) {
      this.queue.push({ id: segment.id, edge, deltaMs })
      this.addPending(segment.id, edge, deltaMs)
      this.processQueue()
    },
    addPending(id, edge, deltaMs) {
      const cur = this.pendingDeltas[id] || { start: 0, end: 0 }
      this.pendingDeltas = { ...this.pendingDeltas, [id]: { ...cur, [edge]: cur[edge] + deltaMs } }
    },
    resetQueue() {
      // Invalidates a running processQueue loop and drops pending items
      this.epoch++
      this.queue = []
      this.pendingDeltas = {}
      this.processing = false
    },
    async processQueue() {
      if (this.processing) return
      this.processing = true
      const epoch = this.epoch
      try {
        while (this.queue.length && epoch === this.epoch) {
          const item = this.queue.shift()
          try {
            // Apply the delta on top of the last confirmed segment
            const seg = this.segments.find((s) => s.id === item.id)
            if (seg) {
              const startMs = item.edge === 'start' ? seg.startMs + item.deltaMs : seg.startMs
              const endMs = item.edge === 'end' ? seg.endMs + item.deltaMs : seg.endMs
              const res = await AbsSegments.updateSegment({ id: item.id, startMs, endMs })
              if (epoch === this.epoch && res?.segment) {
                this.segments = this.segments.map((s) => (s.id === item.id ? res.segment : s))
              }
            }
          } catch (error) {
            // Drop this item; later deltas still apply on top of the confirmed value
            if (epoch === this.epoch) {
              try {
                this.$toast.error(this.$strings.ToastSegmentInvalid)
              } catch (e) {
                console.error('[SegmentsModal] Toast failed', e)
              }
            }
          } finally {
            if (epoch === this.epoch) this.addPending(item.id, item.edge, -item.deltaMs)
          }
        }
      } finally {
        if (epoch === this.epoch) this.processing = false
      }
    },
    async deleteSegment(segment) {
      try {
        await AbsSegments.deleteSegment({ id: segment.id })
      } catch (error) {
        console.error('[SegmentsModal] Failed to delete segment', error)
      }
    },
    isPreviewing(segment, kind) {
      return this.preview?.id === segment.id && this.preview?.kind === kind
    },
    async togglePreview(segment, kind) {
      try {
        if (this.isPreviewing(segment, kind)) {
          this.preview = null
          await AbsSegments.stopPreview()
          return
        }
        this.preview = { id: segment.id, kind }
        if (kind === 'segment') await AbsSegments.previewSegment({ id: segment.id })
        else await AbsSegments.previewTransition({ id: segment.id })
      } catch (error) {
        console.error('[SegmentsModal] Preview failed', error)
        this.preview = null
      }
    },
    onSegmentsChanged(data) {
      this.segments = data?.segments || []
    },
    onPreviewEnded() {
      this.preview = null
    }
  },
  async mounted() {
    this.onSegmentsChangedListener = await AbsSegments.addListener('onSegmentsChanged', this.onSegmentsChanged)
    this.onPreviewEndedListener = await AbsSegments.addListener('onPreviewEnded', this.onPreviewEnded)
  },
  beforeDestroy() {
    this.onSegmentsChangedListener?.remove()
    this.onPreviewEndedListener?.remove()
  }
}
</script>
