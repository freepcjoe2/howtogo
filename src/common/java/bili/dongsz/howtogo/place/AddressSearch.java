package bili.dongsz.howtogo.place;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-mode POI and real-life address matcher with relevance scoring.
 * Supports free-text tokens, Western comma order, Eastern large-to-small hierarchy order,
 * and scoped field prefixes (e.g. {@code city:}, {@code district:}, {@code province:},
 * {@code region:}, {@code street:}, {@code no:}, plus Chinese aliases like {@code 市:} and {@code 区:}).
 */
public final class AddressSearch {

    private static final Pattern SCOPED_PATTERN = Pattern.compile(
            "([A-Za-z#\\u4e00-\\u9fff]+)\\s*[:：]\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s,，>/>／]+))");

    private AddressSearch() {
    }

    public record Result(boolean matched, int score, boolean matchedByAddress, boolean matchedByDescription) {
        public static final Result NO_MATCH = new Result(false, 0, false, false);
    }

    private enum Field {
        REGION,
        PROVINCE,
        CITY,
        DISTRICT,
        STREET,
        NUMBER
    }

    private record ScopedFilter(Field field, String value) {
    }

    public static Result match(String rawQuery,
                               AddressQueryMode mode,
                               String placeName,
                               String coordinates,
                               ResolvedPlaceAddress address,
                               PlaceDetails details,
                               boolean preferEastern) {
        String query = rawQuery == null ? "" : rawQuery.strip();
        if (query.isEmpty()) {
            return new Result(true, 0, false, false);
        }

        ResolvedPlaceAddress addr = address == null ? ResolvedPlaceAddress.EMPTY : address;
        PlaceDetails det = details == null ? PlaceDetails.EMPTY : details;
        AddressQueryMode activeMode = mode == null ? AddressQueryMode.FLEXIBLE : mode;

        List<ScopedFilter> scoped = new ArrayList<>();
        StringBuilder remainderBuf = new StringBuilder();
        Matcher matcher = SCOPED_PATTERN.matcher(query);
        int lastEnd = 0;
        while (matcher.find()) {
            String key = matcher.group(1);
            Field field = parseFieldKey(key);
            if (field == null) {
                continue;
            }
            remainderBuf.append(query, lastEnd, matcher.start());
            lastEnd = matcher.end();
            String val = firstNonNull(matcher.group(2), matcher.group(3), matcher.group(4));
            if (val != null && !val.isBlank()) {
                scoped.add(new ScopedFilter(field, normalizeToken(val)));
            }
        }
        remainderBuf.append(query, lastEnd, query.length());
        String remainder = remainderBuf.toString().strip();

        int scopedScore = 0;
        for (ScopedFilter filter : scoped) {
            String fieldValue = fieldText(addr, filter.field());
            String needle = filter.field() == Field.NUMBER ? stripNumberSuffix(filter.value()) : filter.value();
            if (needle.isEmpty() || !fieldValue.contains(needle)) {
                return Result.NO_MATCH;
            }
            scopedScore += fieldValue.equals(needle) ? 260 : 200;
        }

        String nameLow = lower(placeName);
        String coordLow = lower(coordinates);
        String westernLow = lower(addr.format(AddressFormatMode.WESTERN_COMMA, false));
        String easternLow = lower(addr.format(AddressFormatMode.EASTERN_HIERARCHY, true));
        String streetLineLow = lower(addr.westernStreetLine());
        String numLow = lower(addr.streetNumber());
        String streetLow = lower(addr.street());
        String districtLow = lower(addr.district());
        String cityLow = lower(addr.city());
        String provinceLow = lower(addr.province());
        String regionLow = lower(addr.region());
        String descLow = lower(det.description());
        List<String> tagsLow = new ArrayList<>(det.tags().size());
        for (String tag : det.tags()) {
            if (tag != null && !tag.isBlank()) {
                tagsLow.add(lower(tag));
            }
        }

        if (remainder.isEmpty()) {
            return new Result(true, scopedScore, !scoped.isEmpty(), false);
        }

        String remLow = remainder.toLowerCase(Locale.ROOT);
        boolean hasComma = remLow.indexOf(',') >= 0 || remLow.indexOf('，') >= 0;
        boolean hasSlashOrArrow = remLow.indexOf('>') >= 0 || remLow.indexOf('/') >= 0
                || remLow.indexOf('／') >= 0;

        boolean matched = false;
        boolean nameHit = false;
        boolean addressHit = !scoped.isEmpty();
        boolean descHit = false;
        int score = scopedScore;

        // Direct whole-query matches (highest priority)
        if (!nameLow.isEmpty() && nameLow.contains(remLow)) {
            matched = true;
            nameHit = true;
            if (nameLow.equals(remLow)) {
                score += 1000;
            } else if (nameLow.startsWith(remLow)) {
                score += 600;
            } else {
                score += 400;
            }
        }
        if (!coordLow.isEmpty() && coordLow.contains(remLow)) {
            matched = true;
            score += 150;
        }
        if ((!westernLow.isEmpty() && westernLow.contains(remLow))
                || (!easternLow.isEmpty() && easternLow.contains(remLow))
                || (!streetLineLow.isEmpty() && streetLineLow.contains(remLow))) {
            matched = true;
            addressHit = true;
            score += (westernLow.equals(remLow) || easternLow.equals(remLow) || streetLineLow.equals(remLow))
                    ? 550 : 320;
        }
        if (matchesTags(tagsLow, remLow)) {
            matched = true;
            descHit = true;
            score += 100;
        }
        if (!descLow.isEmpty() && descLow.contains(remLow)) {
            matched = true;
            descHit = true;
            score += 60;
        }

        // Structured mode-specific matching
        String[] smallToLarge = new String[]{streetLineLow, districtLow, cityLow, provinceLow, regionLow};
        String[] largeToSmall = new String[]{regionLow, provinceLow, cityLow, districtLow, streetLow, numLow};

        if (activeMode == AddressQueryMode.COMMA) {
            if (hasComma) {
                int orderScore = matchOrderedSegments(split(remLow, "[,，]+"), smallToLarge, false);
                if (orderScore > 0) {
                    matched = true;
                    addressHit = true;
                    score += orderScore;
                }
            } else if (!matched) {
                int tokenScore = matchAllTokens(remLow, nameLow, coordLow, addr, westernLow, easternLow,
                        tagsLow, descLow);
                if (tokenScore > 0) {
                    matched = true;
                    score += tokenScore;
                    addressHit |= matchesAnyAddressField(remLow, addr);
                }
            }
        } else if (activeMode == AddressQueryMode.HIERARCHY) {
            if (hasSlashOrArrow || hasComma || remLow.indexOf(' ') >= 0) {
                int orderScore = matchOrderedSegments(split(remLow, "[>/>／,，\\s]+"), largeToSmall, true);
                if (orderScore > 0) {
                    matched = true;
                    addressHit = true;
                    score += orderScore;
                } else if (!hasSlashOrArrow && !matched) {
                    int tokenScore = matchAllTokens(remLow, nameLow, coordLow, addr, westernLow, easternLow,
                            tagsLow, descLow);
                    if (tokenScore > 0) {
                        matched = true;
                        score += tokenScore;
                        addressHit |= matchesAnyAddressField(remLow, addr);
                    }
                }
            }
        } else {
            // FLEXIBLE mode: try ordered comma/hierarchy bonuses first, then general unordered multi-token
            if (hasSlashOrArrow) {
                int orderScore = matchOrderedSegments(split(remLow, "[>/>／,，\\s]+"), largeToSmall, true);
                if (orderScore > 0) {
                    matched = true;
                    addressHit = true;
                    score += orderScore;
                }
            } else if (hasComma) {
                int westernOrder = matchOrderedSegments(split(remLow, "[,，]+"), smallToLarge, false);
                int easternOrder = matchOrderedSegments(split(remLow, "[,，]+"), largeToSmall, true);
                int bestOrder = Math.max(westernOrder, easternOrder);
                if (bestOrder > 0) {
                    matched = true;
                    addressHit = true;
                    score += bestOrder;
                }
            }

            if (!matched) {
                int tokenScore = matchAllTokens(remLow, nameLow, coordLow, addr, westernLow, easternLow,
                        tagsLow, descLow);
                if (tokenScore > 0) {
                    matched = true;
                    score += tokenScore;
                    if (matchesTokensAgainstAddress(remLow, addr)) {
                        addressHit = true;
                    }
                    if (!nameHit && !addressHit && (matchesTags(tagsLow, remLow) || !descLow.isEmpty())) {
                        descHit = true;
                    }
                }
            }
        }

        if (!matched) {
            return Result.NO_MATCH;
        }
        // Only count as address-matched / description-matched for display subtitle when the name itself didn't hit
        boolean showAddressLine = addressHit && !nameHit && addr.hasStructuredFields();
        boolean showDescriptionLine = !nameHit && !showAddressLine && descHit;
        return new Result(true, Math.max(1, score), showAddressLine, showDescriptionLine);
    }

    /**
     * Checks that every segment matches a field in non-decreasing index order across {@code levels}.
     * Returns positive score on success, 0 on failure.
     */
    private static int matchOrderedSegments(List<String> segments, String[] levels, boolean allowCombinedLast) {
        if (segments.isEmpty()) {
            return 0;
        }
        int cursor = 0;
        int totalScore = 50;
        Set<Integer> matchedIndices = new HashSet<>();
        for (int s = 0; s < segments.size(); s++) {
            String rawSeg = segments.get(s);
            String seg = stripNumberSuffix(rawSeg);
            if (seg.isEmpty()) {
                seg = rawSeg;
            }
            int foundAt = -1;
            for (int lvl = cursor; lvl < levels.length; lvl++) {
                String candidate = levels[lvl];
                if (!candidate.isEmpty() && (candidate.contains(rawSeg) || candidate.contains(seg))) {
                    foundAt = lvl;
                    break;
                }
            }
            if (foundAt < 0 && allowCombinedLast && cursor <= levels.length - 2) {
                String combined = (levels[levels.length - 2] + " " + levels[levels.length - 1]).strip();
                if (!combined.isEmpty() && (combined.contains(rawSeg) || combined.contains(seg))) {
                    foundAt = levels.length - 1;
                }
            }
            if (foundAt < 0) {
                return 0;
            }
            matchedIndices.add(foundAt);
            cursor = foundAt;
            totalScore += 120;
        }
        return totalScore + matchedIndices.size() * 20;
    }

    private static int matchAllTokens(String remLow,
                                      String nameLow,
                                      String coordLow,
                                      ResolvedPlaceAddress addr,
                                      String westernLow,
                                      String easternLow,
                                      List<String> tagsLow,
                                      String descLow) {
        List<String> tokens = split(remLow, "[,，>/>／\\s]+");
        if (tokens.isEmpty()) {
            return 0;
        }
        String streetLineLow = lower(addr.westernStreetLine());
        String numLow = lower(addr.streetNumber());
        String streetLow = lower(addr.street());
        String distLow = lower(addr.district());
        String cityLow = lower(addr.city());
        String provLow = lower(addr.province());
        String regLow = lower(addr.region());

        int score = 0;
        Set<String> matchedAddrFields = new HashSet<>();
        for (String rawTok : tokens) {
            String tok = rawTok;
            String numTok = stripNumberSuffix(rawTok);
            boolean hit = false;
            if (!nameLow.isEmpty() && nameLow.contains(tok)) {
                hit = true;
                score += 200;
            }
            if (!coordLow.isEmpty() && coordLow.contains(tok)) {
                hit = true;
                score += 100;
            }
            if (!numLow.isEmpty() && !numTok.isEmpty() && numLow.contains(numTok)) {
                hit = true;
                if (matchedAddrFields.add("no")) {
                    score += 120;
                }
            }
            if (!streetLow.isEmpty() && streetLow.contains(tok)) {
                hit = true;
                if (matchedAddrFields.add("street")) {
                    score += 120;
                }
            }
            if (!distLow.isEmpty() && distLow.contains(tok)) {
                hit = true;
                if (matchedAddrFields.add("district")) {
                    score += 120;
                }
            }
            if (!cityLow.isEmpty() && cityLow.contains(tok)) {
                hit = true;
                if (matchedAddrFields.add("city")) {
                    score += 120;
                }
            }
            if (!provLow.isEmpty() && provLow.contains(tok)) {
                hit = true;
                if (matchedAddrFields.add("province")) {
                    score += 120;
                }
            }
            if (!regLow.isEmpty() && regLow.contains(tok)) {
                hit = true;
                if (matchedAddrFields.add("region")) {
                    score += 120;
                }
            }
            if (!hit && ((!streetLineLow.isEmpty() && streetLineLow.contains(tok))
                    || (!westernLow.isEmpty() && westernLow.contains(tok))
                    || (!easternLow.isEmpty() && easternLow.contains(tok)))) {
                hit = true;
                score += 100;
            }
            if (!hit && matchesTags(tagsLow, tok)) {
                hit = true;
                score += 90;
            }
            if (!hit && !descLow.isEmpty() && descLow.contains(tok)) {
                hit = true;
                score += 50;
            }
            if (!hit) {
                return 0;
            }
        }
        return score;
    }

    private static boolean matchesTokensAgainstAddress(String remLow, ResolvedPlaceAddress addr) {
        for (String tok : split(remLow, "[,，>/>／\\s]+")) {
            if (matchesAnyAddressField(tok, addr)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAnyAddressField(String token, ResolvedPlaceAddress addr) {
        String numTok = stripNumberSuffix(token);
        return (!numTok.isEmpty() && lower(addr.streetNumber()).contains(numTok))
                || lower(addr.street()).contains(token)
                || lower(addr.district()).contains(token)
                || lower(addr.city()).contains(token)
                || lower(addr.province()).contains(token)
                || lower(addr.region()).contains(token);
    }

    private static boolean matchesTags(List<String> tagsLow, String needle) {
        for (String tag : tagsLow) {
            if (tag.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static Field parseFieldKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return null;
        }
        return switch (rawKey.trim().toLowerCase(Locale.ROOT)) {
            case "region", "r", "大区", "地区", "区域" -> Field.REGION;
            case "province", "prov", "p", "省", "省份" -> Field.PROVINCE;
            case "city", "c", "市", "城市" -> Field.CITY;
            case "district", "dist", "d", "区", "县", "区县" -> Field.DISTRICT;
            case "street", "st", "road", "s", "街", "路", "街道" -> Field.STREET;
            case "no", "num", "number", "#", "号", "门牌", "门牌号" -> Field.NUMBER;
            default -> null;
        };
    }

    private static String fieldText(ResolvedPlaceAddress addr, Field field) {
        return switch (field) {
            case REGION -> lower(addr.region());
            case PROVINCE -> lower(addr.province());
            case CITY -> lower(addr.city());
            case DISTRICT -> lower(addr.district());
            case STREET -> lower(addr.street());
            case NUMBER -> lower(addr.streetNumber());
        };
    }

    private static List<String> split(String text, String regex) {
        String[] raw = text.split(regex);
        List<String> result = new ArrayList<>(raw.length);
        for (String part : raw) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String stripNumberSuffix(String token) {
        String s = token == null ? "" : token.strip();
        if (s.startsWith("#")) {
            s = s.substring(1).strip();
        }
        if (s.endsWith("号") || s.endsWith("號")) {
            s = s.substring(0, s.length() - 1).strip();
        }
        return s;
    }

    private static String normalizeToken(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }

    private static String firstNonNull(String a, String b, String c) {
        if (a != null) {
            return a;
        }
        return b != null ? b : c;
    }
}
