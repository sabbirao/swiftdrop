//go:build ignore

package main

import (
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
)

func main() {
	const size = 256
	img := image.NewNRGBA(image.Rect(0, 0, size, size))

	bg := color.NRGBA{13, 17, 23, 255}
	accent := color.NRGBA{59, 130, 246, 255}
	white := color.NRGBA{238, 242, 246, 255}

	cx, cy := float64(size)/2.0, float64(size)/2.0
	rad := 52.0

	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			fx, fy := float64(x)+0.5, float64(y)+0.5
			dx := math.Max(math.Abs(fx-cx)-(cx-rad-6), 0)
			dy := math.Max(math.Abs(fy-cy)-(cy-rad-6), 0)
			dist := math.Hypot(dx, dy)
			if dist > rad {
				continue
			}

			c := bg
			r := math.Hypot(fx-cx, fy-cy)
			if r >= 82 && r <= 96 {
				c = accent
			}

			// Upward transfer arrow in center
			inHead := fy >= 58 && fy <= 130 && math.Abs(fx-cx) <= (fy-58)*0.82
			inStem := fy >= 122 && fy <= 194 && math.Abs(fx-cx) <= 22
			if inHead || inStem {
				c = white
			}

			if dist > rad-1.5 {
				alpha := uint8(math.Max(0, math.Min(255, (rad-dist)/1.5*255)))
				c.A = alpha
			}
			img.SetNRGBA(x, y, c)
		}
	}

	f, err := os.Create("icon.png")
	if err != nil {
		panic(err)
	}
	defer f.Close()
	if err := png.Encode(f, img); err != nil {
		panic(err)
	}
}
