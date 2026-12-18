package com.rox.cartridge.debug;

import com.rox.cartridge.Cartridge;
import com.rox.cartridge.INesRom;
import com.rox.region.RegionChoice;

import javax.swing.BorderFactory;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.Font;
import java.util.Map;

/**
 * Plain-text dump of a loaded ROM's header metadata (format, mapper, PRG/CHR size, mirroring, battery,
 * trainer, timing) plus whatever bank/IRQ state {@link Cartridge#debugState()} reports for the current
 * mapper. Timing is what a NES 2.0 header claims; region is what the game runs as (still with NTSC timing).
 */
final class RomInfoPanel extends JPanel {
    private static final int TEXT_COLUMNS = 50;
    //9 header lines (header/mapper/PRG/CHR/mirroring/battery/trainer/timing/region) + 1 blank separator +
    //1 mapper-state heading line, plus one row per debugState() entry appended below it
    private static final int FIXED_ROW_COUNT = 11;

    private final Cartridge cartridge;
    private final RegionChoice region;
    private final JTextArea text;

    RomInfoPanel(final Cartridge cartridge, final RegionChoice region){
        this.cartridge = cartridge;
        this.region = region;
        this.text = new JTextArea(FIXED_ROW_COUNT + cartridge.debugState().size(), TEXT_COLUMNS);
        setLayout(new BorderLayout());
        text.setEditable(false);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 32));
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        add(new JScrollPane(text), BorderLayout.CENTER);
        refresh();
    }

    void refresh(){
        final INesRom rom = cartridge.rom();

        final StringBuilder mapperState = new StringBuilder();
        final Map<String, String> debugState = cartridge.debugState();
        if (debugState.isEmpty()){
            mapperState.append("(fixed mapping, no bank registers)");
        } else {
            mapperState.append("--- Mapper state ---\n");
            debugState.forEach((key, value) -> mapperState.append(String.format("%-14s%s%n", key + ":", value)));
        }

        text.setText(String.format(
                """
                Header:     %s
                Mapper:     %d (%s)
                PRG-ROM:    %d KB
                CHR-ROM:    %d KB
                Mirroring:  %s
                Battery:    %s
                Trainer:    %s
                Timing:     %s
                Region:     %s

                %s
                """,
                headerFormat(rom), rom.mapperNumber(), MapperNames.nameOf(rom.mapperNumber()),
                rom.prgRom().length / 1024, rom.chrRom().length / 1024,
                cartridge.nametableMirroring(), rom.hasBattery(), rom.hasTrainer(), timing(rom), region(region),
                mapperState
        ));
    }

    /** e.g. "PAL (filename)", plus any warning */
    static String region(final RegionChoice region){
        return region.region() + " (" + region.source() + ")" + region.warning().map(warning -> " - " + warning).orElse("");
    }

    static String headerFormat(final INesRom rom){
        return rom.nes2Header().map(header -> "NES 2.0 (submapper " + header.submapper() + ")").orElse("iNES");
    }

    static String timing(final INesRom rom){
        return rom.nes2Header().map(header -> header.timing().toString()).orElse("not in header");
    }
}
