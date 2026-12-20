package com.rox.region;

import com.rox.cartridge.INesRom;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Picks a ROM's region; first match wins:
 * <ol>
 *   <li>NES 2.0 timing byte - multiple-region runs as NTSC, Dendy as PAL with a warning</li>
 *   <li>iNES TV system bit</li>
 *   <li>a filename tag: {@code (E)}, {@code (Europe)}, {@code (PAL)} or {@code (EU)}</li>
 *   <li>NTSC</li>
 * </ol>
 */
public final class RegionDetector {
    static final String DENDY_WARNING = "Dendy timing isn't emulated - running as PAL";
    private static final Set<String> PAL_TAGS = Set.of("e", "europe", "pal", "eu");
    private static final Pattern TAG = Pattern.compile("\\(([^)]*)\\)");

    private RegionDetector(){
    }

    public static RegionChoice detect(final String fileName, final INesRom rom){
        if (rom.isNes2()){
            return fromTiming(rom.nes2Header().orElseThrow().timing());
        }
        if (rom.iNesTvSystemIsPal()){
            return new RegionChoice(Region.PAL, RegionChoice.Source.HEADER);
        }
        if (hasPalTag(fileName)){
            return new RegionChoice(Region.PAL, RegionChoice.Source.FILENAME);
        }
        return new RegionChoice(Region.NTSC, RegionChoice.Source.DEFAULT);
    }

    private static RegionChoice fromTiming(final INesRom.CpuPpuTiming timing){
        return switch (timing){
            case NTSC, MULTIPLE_REGION -> new RegionChoice(Region.NTSC, RegionChoice.Source.HEADER);
            case PAL -> new RegionChoice(Region.PAL, RegionChoice.Source.HEADER);
            case DENDY -> new RegionChoice(Region.PAL, RegionChoice.Source.HEADER, Optional.of(DENDY_WARNING));
        };
    }

    private static boolean hasPalTag(final String fileName){
        final Matcher tags = TAG.matcher(fileName);
        while (tags.find()){
            if (PAL_TAGS.contains(tags.group(1).trim().toLowerCase())){
                return true;
            }
        }
        return false;
    }
}
