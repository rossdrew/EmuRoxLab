package com.rox.region;

import java.util.Optional;

/** The region a game runs as, what chose it, and anything the user should know about the choice */
public record RegionChoice(Region region, Source source, Optional<String> warning) {

    /** What chose the region */
    public enum Source {
        HEADER("header"),
        FILENAME("filename"),
        DEFAULT("default"),
        OVERRIDE("override");

        private final String label;

        Source(final String label){
            this.label = label;
        }

        @Override
        public String toString(){
            return label;
        }
    }

    public RegionChoice(final Region region, final Source source){
        this(region, source, Optional.empty());
    }
}
