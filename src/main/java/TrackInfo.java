public record TrackInfo(String title, String artist, int durationSeconds) {
    public String display() {
        return artist + " - " + title;
    }
}