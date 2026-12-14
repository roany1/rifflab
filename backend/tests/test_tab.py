import sys; sys.path.insert(0,".")
from app import tab as T
tempo=120; beat=0.5
# riff: E5 power chord, scala pentatonica di Mi minore in posizione, accordo di Sol aperto
notes=[]
t=0.0
for p in [40,47,52]: notes.append(T.Note(p,t,t+0.5))      # E5
t=0.5
for p in [64,67,69,71,74,76,74,71]:                          # pentatonica alta
    notes.append(T.Note(p,t,t+0.25)); t+=0.25
for p in [43,47,50,55,59,67]: notes.append(T.Note(p,t,t+1.0))  # G aperto
beats=[i*beat for i in range(16)]
ev=T.quantize(notes,beats,tempo)
ev=T.assign_frets(ev,T.TUNINGS["guitar"])
for e in ev: print(e.slot,e.length,[T.midi_name(p) for p in e.pitches],e.frets)
print(T.to_ascii(ev,T.TUNINGS["guitar"]))
print(T.to_alphatex(ev,T.TUNINGS["guitar"],tempo))
# controllo: ogni battuta somma 16 sedicesimi
for i,bar in enumerate(T._bars(ev)): assert sum(x[2] for x in bar)==16,(i,bar)
print("battute OK")
