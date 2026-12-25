package com.aimemory.shared.nlp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared, dependency-free text analysis helpers used by the offline embedding,
 * query rewriting, re-ranking and memory extraction paths.
 *
 * <p>The helpers are deliberately deterministic so the same text always maps to
 * the same features across service restarts and machines. They combine lexical
 * normalization (light stemming, stop-word removal) with a small curated concept
 * lexicon so that related terms (for example "live" and "reside", or "prefer"
 * and "favorite") have some semantic overlap even when no external embedding or
 * LLM provider is configured.</p>
 *
 * @author agent
 * @since 1.0.0
 */
public final class TextAnalysis {

    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "been", "being", "but", "by",
            "can", "could", "did", "do", "does", "doing", "for", "from", "had", "has",
            "have", "having", "he", "her", "here", "hers", "him", "his", "how", "i",
            "if", "in", "into", "is", "it", "its", "just", "me", "more", "most", "my",
            "no", "nor", "not", "of", "on", "or", "our", "ours", "out", "over", "own",
            "she", "should", "so", "some", "such", "than", "that", "the", "their",
            "theirs", "them", "then", "there", "these", "they", "this", "those", "to",
            "too", "under", "until", "up", "very", "was", "we", "were", "what", "when",
            "where", "which", "while", "who", "whom", "why", "will", "with", "would",
            "you", "your", "yours", "about", "above", "after", "again", "against", "all",
            "am", "any", "because", "before", "below", "between", "both", "during",
            "each", "few", "further", "myself", "ourselves", "themselves", "yourself",
            "yourselves", "himself", "herself", "itself", "tell", "please"
    );

    private static final Map<String, String> CONTRACTIONS = Map.ofEntries(
            Map.entry("what's", "what is"),
            Map.entry("where's", "where is"),
            Map.entry("who's", "who is"),
            Map.entry("how's", "how is"),
            Map.entry("when's", "when is"),
            Map.entry("i'm", "i am"),
            Map.entry("i've", "i have"),
            Map.entry("i'd", "i would"),
            Map.entry("i'll", "i will"),
            Map.entry("you're", "you are"),
            Map.entry("you've", "you have"),
            Map.entry("you'll", "you will"),
            Map.entry("we're", "we are"),
            Map.entry("we've", "we have"),
            Map.entry("we'll", "we will"),
            Map.entry("they're", "they are"),
            Map.entry("they've", "they have"),
            Map.entry("it's", "it is"),
            Map.entry("that's", "that is"),
            Map.entry("there's", "there is"),
            Map.entry("don't", "do not"),
            Map.entry("doesn't", "does not"),
            Map.entry("didn't", "did not"),
            Map.entry("can't", "cannot"),
            Map.entry("won't", "will not"),
            Map.entry("isn't", "is not"),
            Map.entry("aren't", "are not"),
            Map.entry("wasn't", "was not"),
            Map.entry("weren't", "were not"),
            Map.entry("haven't", "have not"),
            Map.entry("hasn't", "has not"),
            Map.entry("hadn't", "had not"),
            Map.entry("wouldn't", "would not"),
            Map.entry("shouldn't", "should not"),
            Map.entry("couldn't", "could not"),
            Map.entry("let's", "let us")
    );

    private static final Map<String, Set<String>> CONCEPT_ALIASES = new LinkedHashMap<>();
    private static final Map<String, Set<String>> TERM_TO_CONCEPTS = new HashMap<>();

    static {
        addConcept("residence", "live", "lives", "living", "reside", "resides", "residence",
                "home", "hometown", "city", "address", "located", "location", "neighborhood",
                "apartment", "house", "moved", "move", "seattle", "london", "york", "country");
        addConcept("preference", "prefer", "prefers", "preference", "preferred", "like", "likes",
                "love", "loves", "favorite", "favourite", "enjoy", "enjoys", "fond", "rather");
        addConcept("dislike", "dislike", "hate", "hates", "avoid", "avoids", "allergic", "allergy",
                "intolerant", "cannot", "allergies");
        addConcept("work", "work", "works", "working", "job", "career", "occupation", "profession",
                "employer", "company", "office", "role", "title", "business", "employed", "freelance");
        addConcept("education", "study", "studies", "student", "school", "university", "college",
                "degree", "major", "class", "course", "learn", "learning", "education", "trained");
        addConcept("travel", "travel", "travelling", "traveling", "trip", "vacation", "flight",
                "fly", "visiting", "visit", "abroad", "destination", "hotel", "itinerary", "journey");
        addConcept("food", "eat", "eats", "eating", "food", "meal", "breakfast", "lunch", "dinner",
                "restaurant", "cuisine", "dish", "cook", "cooking", "recipe", "vegetarian", "vegan",
                "coffee", "tea");
        addConcept("health", "health", "healthy", "exercise", "workout", "gym", "doctor", "medical",
                "medicine", "diet", "sleep", "condition", "fitness", "running");
        addConcept("family", "family", "spouse", "wife", "husband", "partner", "children", "child",
                "kids", "kid", "son", "daughter", "parent", "mother", "father", "brother", "sister",
                "friend", "friends");
        addConcept("finance", "money", "budget", "salary", "income", "finance", "financial", "expense",
                "spend", "spending", "save", "savings", "invest", "investment", "bank", "payment",
                "cost", "price", "subscription", "billing");
        addConcept("technology", "computer", "laptop", "phone", "software", "application", "code",
                "coding", "programming", "developer", "engineer", "technology", "tech", "ai",
                "machine", "data", "cloud", "server", "database", "java", "python", "javascript",
                "framework", "api");
        addConcept("communication", "email", "mail", "call", "contact", "message", "chat", "text",
                "calendar", "meeting", "schedule", "appointment", "remind", "reminder");
        addConcept("time", "morning", "evening", "night", "daily", "weekly", "monthly", "weekend",
                "today", "tomorrow", "birthday", "anniversary", "date", "schedule", "always", "never");
        addConcept("pet", "pet", "dog", "cat", "puppy", "kitten", "animal", "bird");
        addConcept("hobby", "hobby", "sport", "game", "music", "book", "reading", "movie", "film",
                "art", "painting", "photography", "hiking", "swimming", "football", "cricket",
                "tennis", "chess", "traveling");
        addConcept("shopping", "buy", "bought", "purchase", "shopping", "store", "order", "deliver",
                "delivery", "online", "shop");
        addConcept("goals", "goal", "plan", "planning", "intend", "intention", "target", "dream",
                "wish", "hope", "project", "aim", "want");
        addConcept("identity", "name", "called", "age", "gender", "nationality", "language", "speak",
                "identity");
    }

    private TextAnalysis() {
    }

    private static void addConcept(String concept, String... terms) {
        Set<String> set = CONCEPT_ALIASES.computeIfAbsent(concept, k -> new LinkedHashSet<>());
        for (String term : terms) {
            String stem = simpleStem(term);
            set.add(stem);
            TERM_TO_CONCEPTS.computeIfAbsent(stem, k -> new LinkedHashSet<>()).add(concept);
            TERM_TO_CONCEPTS.computeIfAbsent(term, k -> new LinkedHashSet<>()).add(concept);
        }
    }

    /**
     * Lower-cases text, normalizes whitespace and expands common contractions.
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String result = text.toLowerCase(Locale.ROOT)
                .replace('\u2019', '\'')
                .replace('\u2018', '\'')
                .replaceAll("\\s+", " ")
                .trim();
        for (Map.Entry<String, String> entry : CONTRACTIONS.entrySet()) {
            result = result.replace(entry.getKey(), entry.getValue());
        }
        return result;
    }

    /**
     * Rewrites common question filler and contractions into a cleaner query string.
     * Returns clean text unchanged.
     */
    public static String cleanQuery(String query) {
        if (query == null) {
            return "";
        }
        String result = normalize(query);
        String[] fillers = {
                "can you tell me ", "could you tell me ", "please tell me ", "i want to know ",
                "do you remember ", "tell me about ", "what do you know about ", "remember "
        };
        for (String filler : fillers) {
            if (result.startsWith(filler)) {
                result = result.substring(filler.length()).trim();
            }
        }
        result = result.replaceAll("\\s+", " ").trim();
        return result.isEmpty() ? query.trim() : result;
    }

    /**
     * Tokenizes normalized text into words and numbers.
     */
    public static List<String> tokenize(String text) {
        String normalized = normalize(text);
        List<String> tokens = new ArrayList<>();
        if (normalized.isEmpty()) {
            return tokens;
        }
        for (String part : normalized.split("[^\\p{L}\\p{N}]+")) {
            if (!part.isBlank()) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    /**
     * Content terms (normalized, stop-words removed, lightly stemmed).
     */
    public static List<String> contentTerms(String text) {
        List<String> result = new ArrayList<>();
        for (String token : tokenize(text)) {
            if (STOP_WORDS.contains(token) || token.length() <= 1) {
                continue;
            }
            String stem = simpleStem(token);
            if (!result.contains(stem)) {
                result.add(stem);
            }
        }
        return result;
    }

    /**
     * Light, deterministic stemming sufficient for lexical matching.
     */
    public static String simpleStem(String token) {
        if (token == null) {
            return "";
        }
        String value = token.toLowerCase(Locale.ROOT).trim();
        if (value.length() <= 3) {
            return value;
        }
        if (value.endsWith("'s")) {
            value = value.substring(0, value.length() - 2);
        }
        if (value.endsWith("ies") && value.length() > 4) {
            return value.substring(0, value.length() - 3) + "y";
        }
        if (value.endsWith("sses") && value.length() > 5) {
            return value.substring(0, value.length() - 2);
        }
        if (value.endsWith("ing") && value.length() > 5) {
            return value.substring(0, value.length() - 3);
        }
        if (value.endsWith("ed") && value.length() > 4) {
            return value.substring(0, value.length() - 2);
        }
        if (value.endsWith("es") && value.length() > 4
                && !value.endsWith("ses") && !value.endsWith("xes") && !value.endsWith("zes")) {
            return value.substring(0, value.length() - 1);
        }
        if (value.endsWith("s") && !value.endsWith("ss") && !value.endsWith("us")
                && !value.endsWith("is") && value.length() > 3) {
            return value.substring(0, value.length() - 1);
        }
        return value;
    }

    /**
     * Returns concept identifiers associated with a term/stem.
     */
    public static Set<String> conceptsFor(String term) {
        if (term == null || term.isBlank()) {
            return Set.of();
        }
        String raw = term.toLowerCase(Locale.ROOT);
        Set<String> concepts = TERM_TO_CONCEPTS.get(raw);
        if (concepts != null) {
            return concepts;
        }
        String stem = simpleStem(raw);
        concepts = TERM_TO_CONCEPTS.get(stem);
        if (concepts != null) {
            return concepts;
        }
        // Prefix fallback: "liv" (from living) matches "live"/"lives" stems.
        if (stem.length() >= 4) {
            Set<String> found = new LinkedHashSet<>();
            for (String candidate : TERM_TO_CONCEPTS.keySet()) {
                if (candidate.length() >= 4
                        && (candidate.startsWith(stem) || stem.startsWith(candidate))) {
                    found.addAll(TERM_TO_CONCEPTS.get(candidate));
                }
            }
            if (!found.isEmpty()) {
                return found;
            }
        }
        return Set.of();
    }

    /**
     * Whether two terms are lexically or conceptually related.
     */
    public static boolean termsMatch(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String left = simpleStem(a);
        String right = simpleStem(b);
        if (left.equals(right)) {
            return true;
        }
        if (left.length() >= 4 && right.length() >= 4
                && (left.startsWith(right) || right.startsWith(left))) {
            return true;
        }
        Set<String> leftConcepts = conceptsFor(a);
        if (leftConcepts.isEmpty()) {
            return false;
        }
        for (String concept : conceptsFor(b)) {
            if (leftConcepts.contains(concept)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Concept tokens (for example {@code __concept_residence}) found in text.
     */
    public static Set<String> expandConcepts(String text) {
        Set<String> concepts = new LinkedHashSet<>();
        for (String token : tokenize(text)) {
            if (STOP_WORDS.contains(token)) {
                continue;
            }
            for (String concept : conceptsFor(token)) {
                concepts.add("__concept_" + concept);
            }
        }
        return concepts;
    }

    /**
     * Human-readable related terms for a query (used by local HyDE and re-ranking).
     */
    public static List<String> relatedTerms(String text) {
        Set<String> terms = new LinkedHashSet<>();
        for (String token : contentTerms(text)) {
            for (String concept : conceptsFor(token)) {
                Set<String> aliases = CONCEPT_ALIASES.get(concept);
                if (aliases != null) {
                    int added = 0;
                    for (String alias : aliases) {
                        if (!alias.equals(token) && alias.length() > 2) {
                            terms.add(alias);
                            if (++added >= 4) {
                                break;
                            }
                        }
                    }
                }
            }
        }
        return new ArrayList<>(terms);
    }

    /**
     * Deterministic semantic-ish hashed embedding for offline use.
     *
     * <p>Features include content unigrams, adjacent word bigrams, character trigrams
     * (to capture morphology and small typos) and curated semantic concept tokens.
     * Features are signed-hashed into the requested dimension and L2-normalized.</p>
     */
    public static List<Double> hashedEmbedding(String text, int dimension) {
        int dim = Math.max(1, dimension);
        double[] vector = new double[dim];
        String normalized = normalize(text);
        List<String> tokens = tokenize(normalized);
        List<String> content = new ArrayList<>();
        for (String token : tokens) {
            if (!STOP_WORDS.contains(token) && token.length() > 1) {
                content.add(token);
            }
        }
        if (content.isEmpty()) {
            content.addAll(tokens);
        }

        Map<String, Double> features = new HashMap<>();
        for (int i = 0; i < content.size(); i++) {
            String token = content.get(i);
            String stem = simpleStem(token);
            addFeature(features, "w:" + stem, 1.0);
            if (i + 1 < content.size()) {
                addFeature(features, "b:" + stem + "_" + simpleStem(content.get(i + 1)), 0.65);
            }
            for (String concept : conceptsFor(token)) {
                addFeature(features, "__concept_" + concept, 0.8);
            }
            addCharNgrams(features, token, 0.22);
        }

        if (features.isEmpty()) {
            addFeature(features, "raw:" + normalized, 1.0);
        }

        for (Map.Entry<String, Double> feature : features.entrySet()) {
            int hash = stableHash(feature.getKey());
            int index = Math.floorMod(hash, dim);
            int signHash = stableHash("sign:" + feature.getKey());
            double sign = (signHash & 1) == 0 ? 1.0 : -1.0;
            vector[index] += sign * feature.getValue();
        }

        double norm = 0.0;
        for (int i = 0; i < dim; i++) {
            double value = vector[i];
            // Sublinear term-frequency damping keeps repeated words from dominating.
            value = Math.signum(value) * Math.log1p(Math.abs(value));
            vector[i] = value;
            norm += value * value;
        }
        norm = Math.sqrt(norm);
        List<Double> result = new ArrayList<>(dim);
        if (norm > 0.0) {
            for (double value : vector) {
                result.add(value / norm);
            }
        } else {
            for (int i = 0; i < dim; i++) {
                result.add(i == 0 ? 1.0 : 0.0);
            }
        }
        return result;
    }

    private static void addFeature(Map<String, Double> features, String feature, double weight) {
        if (feature == null || feature.isBlank()) {
            return;
        }
        features.merge(feature, weight, Double::sum);
    }

    private static void addCharNgrams(Map<String, Double> features, String token, double weight) {
        String padded = "#" + token + "$";
        if (padded.length() <= 3) {
            addFeature(features, "c:" + padded, weight);
            return;
        }
        for (int i = 0; i + 3 <= padded.length(); i++) {
            addFeature(features, "c:" + padded.substring(i, i + 3), weight);
        }
    }

    /**
     * FNV-1a 32-bit hash. Stable across JVM runs (unlike relying on implementation details).
     */
    public static int stableHash(String value) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 0x01000193;
        }
        return hash;
    }

    /**
     * Cosine similarity for equal-length vectors; returns 0 if either is empty.
     */
    public static double cosineSimilarity(List<Double> left, List<Double> right) {
        if (left == null || right == null || left.isEmpty() || left.size() != right.size()) {
            return 0.0;
        }
        double dot = 0.0;
        double leftNorm = 0.0;
        double rightNorm = 0.0;
        for (int i = 0; i < left.size(); i++) {
            double l = left.get(i);
            double r = right.get(i);
            dot += l * r;
            leftNorm += l * l;
            rightNorm += r * r;
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    /**
     * Returns all known concept names with their alias sets (read-only view).
     */
    public static Map<String, Set<String>> conceptAliases() {
        return java.util.Collections.unmodifiableMap(CONCEPT_ALIASES);
    }
}
