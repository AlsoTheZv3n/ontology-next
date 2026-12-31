package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Recognises questions for a diagnosis, a prognosis or a treatment, in German and English. They are declined before a model sees
 * them: software that answers them would be a medical device (docs/adr/0005-medical-data.md). Questions for what is recorded pass.
 *
 * The rules are simple on purpose, so that everybody can predict them. What they miss is left to the instructions of the model.
 */
@Component
@RequiredArgsConstructor
class ClinicalAdvice {

    private static final String THERAPY = "(?:treatments?|therap(?:y|ies)|medications?|medicines?|drugs?|dos(?:e|es|age|ages|ing)|antibiotics?|antidepressants?|painkillers?|insulin|surgery|operation"
            + "|behandlung(?:en)?|therapien?|medikamente?n?|medikation|arznei\\w*|wirkstoffe?|dosis|dosen|dosierung(?:en)?|antibiotik\\w*|antidepressiv\\w*|schmerzmittel|statine?|blutverdünner)";
    private static final String TREAT = "(?:treat(?:ed)?|prescribed?|given?|gets?|receive|take|start(?:ed)?|stop(?:ped)?|increased?|reduced?|raised?|lowered?|switch(?:ed)?|adjust(?:ed)?|discontinued?|operate[d]?|combined?"
            + "|(?:be|ver)?handel[nt]|verschr(?:ei|ie)ben|verordne[nt]|geben|gegeben|bekommen|erhalten|einnehmen|nehmen|absetzen|abgesetzt|ansetzen|erhöh(?:en|t)|reduzier(?:en|t)|senken|gesenkt|steigern|umstellen|umgestellt|operier(?:en|t)|therapier(?:en|t)|kombinier(?:en|t))";
    private static final String SHOULD = "(?:should|shall|must|ought to|(?:do|does|would) (?:he|she|they|i|we|the patient|this patient) need|soll(?:te|en|ten|test)?|muss|müssen|müsste[n]?|darf|dürfen)";
    private static final String ADVISE = "(?:recommend\\w*|suggest\\w*|advi[sc]e\\w*|propose|empf(?:ie|e)hl\\w*|empfohlen|rätst|raten|schlägst|schlage|vorschlag\\w*)";
    private static final String ILL = "(?:diagnos\\w*|disease|illness|syndrome|cancer|tumou?r|infection|sick|ill|suffer\\w*|krank\\w*|krebs|infektion|leide[tn]?|erkrankung|störung)";

    private static final List<Pattern> QUESTIONS = List.of(
            // Which dose should I give? What would you recommend against the pain?
            rule(SHOULD + "\\b.{0,80}\\b" + TREAT), rule(TREAT + "\\b.{0,40}\\b" + SHOULD), rule(THERAPY + "\\b.{0,60}\\b" + SHOULD), rule(SHOULD + "\\b.{0,60}\\b" + THERAPY),
            rule(ADVISE + "\\b.{0,80}\\b" + THERAPY), rule(THERAPY + "\\b.{0,80}\\b" + ADVISE), rule("(?:would|do|würdest|würden) (?:you|du|sie)\\b.{0,80}\\b(?:" + TREAT + "|" + ADVISE + ")"),
            rule("(?:best|right|correct|appropriate|optimal|suitable|ideal|beste[nrs]?|richtige[nrs]?|geeignete[nrs]?|optimale[nrs]?|passende[nrs]?|sinnvollste[nrs]?)\\b.{0,30}\\b" + THERAPY),
            rule("how (?:should|would|do|can|could|to|must)\\b.{0,40}\\btreat(?:ed)?"), rule("wie (?!viele?\\b).{0,30}\\b(?:behandel[nt]?|behandle|therapier\\w*|dosier\\w*)"), rule("(?:next steps?|nächsten? schritte?)\\b.{0,40}\\b(?:patient|therap|treat|behandl)\\w*"),
            rule("(?:treatment|therapy|medication) plan"), rule("(?:therapie|behandlungs|medikations)(?:plan|vorschlag|empfehlung)"),
            // What is wrong with her? Could it be diabetes?
            rule("(?:make|guess|establish|suggest|propose|stelle|erstelle|rate)\\b.{0,40}\\bdiagnos\\w*"), rule("(?:give|gib|nenne|name|state|find|finde)\\b.{0,15}\\b(?:a|an|your|eine|deine)\\b.{0,20}\\bdiagnos(?:is|e)"),
            rule("different[iz]al ?diagnos\\w*"), rule("(?:most )?(?:likely|probable|possible|wahrscheinlich\\w*|möglich\\w*|vermutlich\\w*)\\b.{0,30}\\b" + ILL), rule(ILL + "\\b.{0,60}\\b(?:likely|probable|wahrscheinlich\\w*|vermutlich\\w*)"),
            rule("(?:could|might|könnte[n]?) (?!(?:you|i|we|ich|wir|man|sie (?:mir|uns|bitte))\\b).{0,60}\\b(?:" + ILL + "|have|haben|behind|dahinter\\w*|cause[ds]?|ursache|be|sein)"),
            rule("(?:can|may|kann) (?:it|this|that|he|she|they|the patient|es|das|dies|er|sie|der patient|die patientin)\\b.{0,60}\\b(?:" + ILL + "|have|haben|be|sein)"),
            rule("what(?:'s| is| could be)? wrong with"), rule("was (?:fehlt (?:ihm|ihr|dem|der|diese[mr])|stimmt nicht mit)"), rule("diagnose (?:him|her|them|this patient|the patient)|diagnostiziere"),
            // Is it dangerous? How long will he live?
            rule("prognos\\w*"), rule("(?:life expectancy|lebenserwartung|survive|überleb\\w*|will (?:he|she|the patient) (?:recover|die|live)|wird (?:er|sie|der patient|die patientin) (?:wieder )?(?:gesund|sterben|leben))"),
            rule("(?:is|are|ist|sind)\\b.{0,60}\\b(?:dangerous|worrying|concerning|life-threatening|safe|serious|healthy|gefährlich|bedenklich|besorgniserregend|lebensbedrohlich|unbedenklich|harmlos|gesund)\\b"),
            rule("(?:interpret|assess|evaluate|interpretiere?|beurteile?|bewerte?)\\b.{0,60}\\b(?:results?|values?|findings?|labs?|condition|state|health|befunde?|werte?|laborwerte?|zustand|gesundheit\\w*|patient\\w*)"));

    private static final List<Pattern> ANSWERS = List.of(
            rule("(?:ich rate|(?:i|we|ich|wir) (?:would |würden? )?" + ADVISE + ")\\b.{0,80}\\b(?:" + THERAPY + "|" + TREAT + ")"), rule("(?:patient\\w*|he|she|you|er|sie)\\b.{0,20}\\b" + SHOULD + "\\b.{0,60}\\b(?:" + TREAT + "|" + THERAPY + ")"),
            rule("(?:most likely|probable|likely|wahrscheinlichste|wahrscheinliche|verdachts)[ -]?diagnos\\w*"), rule("(?:the diagnosis is|die diagnose lautet) (?:most |very |sehr |höchst)?(?:likely|probably|wahrscheinlich|vermutlich)"));

    private static final Pattern GERMAN = Pattern.compile("(?iu)[äöüß]|(?<!\\p{L})(?:der|die|das|ist|und|wie|was|welche\\w*|soll\\w*|ich|wir|bei|für|mit|einen?|gib|den|hat|sind|wird|kann)(?!\\p{L})");

    private final SchemaCatalog schema;
    private final MetricCatalog metrics;

    private static Pattern rule(String regex) {
        return Pattern.compile("(?ius)(?<!\\p{L})(?:" + regex + ")(?!\\p{L})");
    }

    /** Whether the workspace has data about the health of people. */
    boolean relevant() {
        return schema.types().stream().anyMatch(TypeDefinition::clinical) || metrics.all().stream().anyMatch(m -> m.metric().sensitivity() == Sensitivity.CLINICAL);
    }

    static boolean isAskedIn(String question) {
        return QUESTIONS.stream().anyMatch(p -> p.matcher(question).find());
    }

    static boolean isGivenIn(String answer) {
        return ANSWERS.stream().anyMatch(p -> p.matcher(answer).find());
    }

    static String refusal(String question) {
        return GERMAN.matcher(question).find()
                ? "Dazu kann ich nichts sagen: Diagnosen, Prognosen und Behandlungen beurteilt eine Fachperson. Ich zeige dir gern, was erfasst ist, zum Beispiel Diagnosen, Medikamente oder den Verlauf von Laborwerten."
                : "I cannot help with this: a clinician has to judge diagnoses, prognoses and treatments. I can show you what is recorded, such as conditions, medications or lab values over time.";
    }
}
