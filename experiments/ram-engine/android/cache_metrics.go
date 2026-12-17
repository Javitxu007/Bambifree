package torrstor

// Reports allocated backing buffers, including partially received pieces,
// rather than just the payload byte count.
func (c *Cache) BambiAllocatedBytes() int64 {
    var total int64
    for _, piece := range c.getPieces() {
        if piece.mPiece != nil { total += piece.mPiece.allocated() }
    }
    return total
}
