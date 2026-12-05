import { registerPlugin, WebPlugin } from '@capacitor/core'

// Segment skipping is Android only; the web implementation is a no-op stub.
class AbsSegmentsWeb extends WebPlugin {
  async getSegments() {
    return { segments: [], available: false, accurate: false, insideSegmentId: null }
  }
  async getCurrentTimeMs() {
    return { value: 0 }
  }
  async addSegment() {
    return {}
  }
  async updateSegment() {
    return {}
  }
  async deleteSegment() {
    return {}
  }
  async previewSegment() {
    return {}
  }
  async previewTransition() {
    return {}
  }
  async stopPreview() {
    return {}
  }
  async skipCurrentSegment() {
    return {}
  }
  async undoLastSkip() {
    return {}
  }
  async exportSegments() {
    return { cancelled: true }
  }
  async pickImportFile() {
    return { cancelled: true }
  }
  async applyImport() {
    return {}
  }
  async deleteAllSegments() {
    return {}
  }
}

const AbsSegments = registerPlugin('AbsSegments', {
  web: () => new AbsSegmentsWeb()
})

export { AbsSegments }
